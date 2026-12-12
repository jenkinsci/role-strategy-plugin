package org.jenkinsci.plugins.rolestrategy.playwright;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.junit.UsePlaywright;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Item;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.rolestrategy.playwright.config.PlaywrightConfig;
import org.jenkinsci.plugins.rolestrategy.playwright.helpers.UITestHelper;
import org.jenkinsci.plugins.rolestrategy.playwright.pages.AssignRolesPage;
import org.jenkinsci.plugins.rolestrategy.playwright.pages.ManageRolesPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * End-to-end UI tests for managing roles from a folder, as someone who may configure the folder but is no role admin.
 */
@WithJenkins
@UsePlaywright(PlaywrightConfig.class)
@DisplayName("Folder roles pages")
class FolderRolesUITest {

  private RoleBasedAuthorizationStrategy rbas;
  private String baseUrl;

  @BeforeEach
  void setUp(JenkinsRule j) throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    rbas = new RoleBasedAuthorizationStrategy();
    rbas.setFolderRoleManagement(true);
    j.jenkins.setAuthorizationStrategy(rbas);
    j.jenkins.createProject(Folder.class, "TeamA").createProject(Folder.class, "Sub");
    j.jenkins.createProject(Folder.class, "TeamB");

    rbas.doAddRole("globalRoles", "read", Jenkins.READ.getId(), "false", "", "");
    rbas.doAssignGroupRole("globalRoles", "read", "authenticated");
    rbas.doAddFolderRole("team-a-leads", String.join(",", Item.READ.getId(), Item.DISCOVER.getId(),
        Item.CONFIGURE.getId(), Item.BUILD.getId()), "false", "TeamA", "");
    rbas.doAssignUserRole("projectRoles", "team-a-leads", "lead");
    rbas.doAddFolderRole("team-b-readers", Item.READ.getId(), "false", "TeamB", "");
    baseUrl = j.jenkins.getRootUrl();
  }

  @Test
  @DisplayName("a folder admin adds a role scoped to the folder and assigns it")
  void addRoleAndAssignIt(Page page) {
    UITestHelper.loginAs(page, baseUrl, "lead");

    ManageRolesPage.forFolder(page, baseUrl, "job/TeamA/")
        .goTo()
        .hasRoleCard("team-a-leads")
        .hasNoRoleCard("team-b-readers")
        .clickAddRole()
        .waitForDialog()
        .dialogSetName("team-builders")
        .dialogTogglePermission(Item.BUILD.getId())
        .submitDialog()
        .hasRoleCard("team-builders")
        .roleCardHasFolder("team-builders", "TeamA");

    RoleMap itemRoles = rbas.getRoleMap(RoleType.Project);
    Role role = itemRoles.getRole("team-builders");
    assertThat(role.getFolders(), contains("TeamA"));

    AssignRolesPage.forFolder(page, baseUrl, "job/TeamA/")
        .goTo()
        .clickAddEntry()
        .dialogSetSidName("dev")
        .dialogToggleRole("team-builders")
        .submitDialog()
        .hasSidCard("dev");

    assertThat(itemRoles.getSidEntriesForRole("team-builders"),
        contains(new PermissionEntry(AuthorizationType.USER, "dev")));
  }
}
