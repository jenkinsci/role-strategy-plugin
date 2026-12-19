package org.jenkinsci.plugins.rolestrategy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.jenkinsci.plugins.rolestrategy.PermissionAssert.assertHasNoPermission;
import static org.jenkinsci.plugins.rolestrategy.PermissionAssert.assertHasPermission;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.HudsonPrivateSecurityRealm;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.util.NameValuePair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Managing item roles from a folder: someone who may configure a folder can manage the roles scoped to it and to
 * folders inside it, and nothing else.
 */
@WithJenkins
class FolderRolesActionTest {

  private static final String CONFIGURE_ON_TEAM_A = String.join(",", Item.READ.getId(), Item.DISCOVER.getId(),
      Item.CONFIGURE.getId(), Item.BUILD.getId());

  private JenkinsRule j;
  private RoleBasedAuthorizationStrategy rbas;
  private FreeStyleProject teamAApp;
  private FreeStyleProject lookalikeApp;
  private FreeStyleProject teamBApp;

  @BeforeEach
  void setUp(JenkinsRule j) throws Exception {
    this.j = j;
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    rbas = new RoleBasedAuthorizationStrategy();
    rbas.setFolderRoleManagement(true);
    j.jenkins.setAuthorizationStrategy(rbas);
    j.jenkins.setCrumbIssuer(null);

    Folder teamA = j.jenkins.createProject(Folder.class, "TeamA");
    teamAApp = teamA.createProject(Folder.class, "Sub").createProject(FreeStyleProject.class, "app");
    // Shares the name prefix with TeamA; nothing done from TeamA may reach it.
    lookalikeApp = j.jenkins.createProject(Folder.class, "TeamA-old").createProject(FreeStyleProject.class, "app");
    teamBApp = j.jenkins.createProject(Folder.class, "TeamB").createProject(FreeStyleProject.class, "app");

    rbas.doAddRole("globalRoles", "admin", Jenkins.ADMINISTER.getId(), "false", "", "");
    rbas.doAssignUserRole("globalRoles", "admin", "admin");
    rbas.doAddRole("globalRoles", "read", Jenkins.READ.getId(), "false", "", "");
    rbas.doAssignGroupRole("globalRoles", "read", "authenticated");
    rbas.doAddFolderRole("team-a-leads", CONFIGURE_ON_TEAM_A, "false", "TeamA", "");
    rbas.doAssignUserRole("projectRoles", "team-a-leads", "lead");
    rbas.doAddFolderRole("team-b-readers", String.join(",", Item.READ.getId(), Item.DISCOVER.getId()), "false",
        "TeamB", "");
    rbas.doAssignUserRole("projectRoles", "team-b-readers", "dev");
  }

  /** Lets the user see TeamA without being able to configure it. */
  private void grantReadOnTeamA(String user) throws Exception {
    if (itemRoles().getRole("team-a-readers") == null) {
      rbas.doAddFolderRole("team-a-readers", String.join(",", Item.READ.getId(), Item.DISCOVER.getId()), "false",
          "TeamA", "");
    }
    rbas.doAssignUserRole("projectRoles", "team-a-readers", user);
  }

  private RoleMap itemRoles() {
    return rbas.getRoleMap(RoleType.Project);
  }

  private int post(String user, String path, String... params) throws Exception {
    return request(user, HttpMethod.POST, path, params).getWebResponse().getStatusCode();
  }

  private Page request(String user, HttpMethod method, String path, String... params) throws Exception {
    JenkinsRule.WebClient wc = j.createWebClient();
    wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
    wc.getOptions().setJavaScriptEnabled(false);
    if (user != null) {
      wc.login(user);
    }
    WebRequest request = new WebRequest(new URL(j.getURL(), path), method);
    List<NameValuePair> pairs = new ArrayList<>();
    for (int i = 0; i < params.length; i += 2) {
      pairs.add(new NameValuePair(params[i], params[i + 1]));
    }
    request.setRequestParameters(pairs);
    return wc.getPage(request);
  }

  private int addRole(String user, String folder, String roleName, String folders, String permissionIds)
      throws Exception {
    return post(user, "job/" + folder + "/role-strategy/addFolderRole", "roleName", roleName, "permissionIds",
        permissionIds, "overwrite", "false", "folders", folders);
  }

  @Test
  void folderAdminAddsARoleInsideTheFolderAndAssignsIt() throws Exception {
    assertEquals(200, addRole("lead", "TeamA", "sub-builders", "TeamA/Sub", Item.BUILD.getId()));
    assertEquals(200, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "sub-builders", "user", "dev"));

    Role role = itemRoles().getRole("sub-builders");
    assertNotNull(role);
    assertThat(role.getFolders(), contains("TeamA/Sub"));
    User dev = User.getById("dev", true);
    assertHasPermission(dev, teamAApp, Item.BUILD);
    assertHasNoPermission(dev, Item.BUILD, lookalikeApp, teamBApp);
  }

  @Test
  void rejectsFoldersOutsideTheFolder() throws Exception {
    assertEquals(400, addRole("lead", "TeamA", "escape", "TeamB", Item.BUILD.getId()));
    assertEquals(400, addRole("lead", "TeamA", "escape", "TeamA-old", Item.BUILD.getId()));
    assertEquals(400, addRole("lead", "TeamA", "escape", "TeamA/Sub\nTeamB", Item.BUILD.getId()));
    assertNull(itemRoles().getRole("escape"));
  }

  @Test
  void rejectsPermissionsTheFolderAdminDoesNotHave() throws Exception {
    assertEquals(403, addRole("lead", "TeamA", "deleters", "TeamA", Item.DELETE.getId()));
    assertEquals(403, addRole("lead", "TeamA", "deleters", "TeamA",
        String.join(",", Item.BUILD.getId(), Item.DELETE.getId())));
    assertNull(itemRoles().getRole("deleters"));
  }

  @Test
  void rejectsPermissionTemplates() throws Exception {
    rbas.doAddTemplate("builder", Item.BUILD.getId(), false);
    assertEquals(400, post("lead", "job/TeamA/role-strategy/addFolderRole", "roleName", "templated", "permissionIds",
        Item.BUILD.getId(), "overwrite", "false", "folders", "TeamA", "template", "builder"));
    assertNull(itemRoles().getRole("templated"));
  }

  @Test
  void cannotChangeRolesOutsideTheFolder() throws Exception {
    rbas.doAddRole("projectRoles", "pattern-builders", Item.BUILD.getId(), "false", "TeamA/.*", "");

    assertEquals(403, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "team-b-readers", "user", "lead"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "pattern-builders", "user", "lead"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/unassignUserRole", "type", "projectRoles", "roleName",
        "team-b-readers", "user", "dev"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/removeRoles", "type", "projectRoles", "roleNames",
        "team-b-readers"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/removeRoles", "type", "projectRoles", "roleNames",
        "pattern-builders"));
    // Replacing a role elsewhere with one inside the folder would move its assignments here.
    assertEquals(403, post("lead", "job/TeamA/role-strategy/addFolderRole", "roleName", "team-b-readers",
        "permissionIds", Item.READ.getId(), "overwrite", "true", "folders", "TeamA"));

    assertThat(itemRoles().getRole("team-b-readers").getFolders(), contains("TeamB"));
    assertNotNull(itemRoles().getRole("pattern-builders"));
    assertThat(itemRoles().getSidEntriesForRole("team-b-readers"),
        contains(new PermissionEntry(AuthorizationType.USER, "dev")));
    assertThat(itemRoles().getSidEntriesForRole("pattern-builders"), empty());
  }

  @Test
  void cannotChangeGlobalOrAgentRoles() throws Exception {
    assertEquals(400, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "globalRoles", "roleName",
        "admin", "user", "lead"));
    assertEquals(400, post("lead", "job/TeamA/role-strategy/removeRoles", "type", "globalRoles", "roleNames",
        "admin"));
    // Only the folder role endpoint exists here, so no pattern role can be added.
    assertEquals(404, post("lead", "job/TeamA/role-strategy/addRole", "type", "globalRoles", "roleName", "x",
        "permissionIds", Jenkins.ADMINISTER.getId(), "overwrite", "false"));
    assertHasNoPermission(User.getById("lead", true), j.jenkins, Jenkins.ADMINISTER);
  }

  @Test
  void rolesGrantingMoreThanTheFolderAdminHasAreReadOnly() throws Exception {
    rbas.doAddFolderRole("sub-deleters", Item.DELETE.getId(), "false", "TeamA/Sub", "");

    assertEquals(403, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "sub-deleters", "user", "lead"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/addFolderRole", "roleName", "sub-deleters",
        "permissionIds", Item.BUILD.getId(), "overwrite", "true", "folders", "TeamA/Sub"));
    assertEquals(403, post("lead", "job/TeamA/role-strategy/removeRoles", "type", "projectRoles", "roleNames",
        "sub-deleters"));
    assertHasNoPermission(User.getById("lead", true), teamAApp, Item.DELETE);
    assertNotNull(itemRoles().getRole("sub-deleters"));
  }

  @Test
  void editsAndRemovesRolesInsideTheFolder() throws Exception {
    assertEquals(200, addRole("lead", "TeamA", "sub-builders", "TeamA/Sub", Item.BUILD.getId()));
    assertEquals(200, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "sub-builders", "user", "dev"));
    assertEquals(200, post("lead", "job/TeamA/role-strategy/addFolderRole", "roleName", "sub-builders",
        "permissionIds", Item.READ.getId(), "overwrite", "true", "folders", "TeamA"));
    Role edited = itemRoles().getRole("sub-builders");
    assertThat(edited.getFolders(), contains("TeamA"));
    assertEquals(Set.of(Item.READ), edited.getPermissions());
    assertThat("assignments survive an edit", itemRoles().getSidEntriesForRole("sub-builders"),
        contains(new PermissionEntry(AuthorizationType.USER, "dev")));

    assertEquals(200, post("lead", "job/TeamA/role-strategy/removeRoles", "type", "projectRoles", "roleNames",
        "sub-builders"));
    assertNull(itemRoles().getRole("sub-builders"));
  }

  @Test
  void removingAUserKeepsAssignmentsOutsideTheFolder() throws Exception {
    assertEquals(200, addRole("lead", "TeamA", "sub-builders", "TeamA/Sub", Item.BUILD.getId()));
    assertEquals(200, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "sub-builders", "user", "dev"));

    assertEquals(200, post("lead", "job/TeamA/role-strategy/deleteUser", "type", "projectRoles", "user", "dev"));

    assertThat(itemRoles().getSidEntriesForRole("sub-builders"), empty());
    assertThat(itemRoles().getSidEntriesForRole("team-b-readers"),
        contains(new PermissionEntry(AuthorizationType.USER, "dev")));
  }

  @Test
  void listsOnlyAssignmentsOfRolesInsideTheFolder() throws Exception {
    assertEquals(200, addRole("lead", "TeamA", "sub-builders", "TeamA/Sub", Item.BUILD.getId()));
    assertEquals(200, post("lead", "job/TeamA/role-strategy/assignUserRole", "type", "projectRoles", "roleName",
        "sub-builders", "user", "dev"));

    Page page = request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getRoleAssignments?type=projectRoles");
    assertEquals(200, page.getWebResponse().getStatusCode());
    JSONArray entries = JSONArray.fromObject(page.getWebResponse().getContentAsString());
    List<String> seen = new ArrayList<>();
    for (Object o : entries) {
      JSONObject entry = (JSONObject) o;
      seen.add(entry.getString("name") + ":" + entry.getJSONArray("roles"));
    }
    // team-a-leads is inside TeamA and grants only what lead holds there, so lead can manage it too.
    assertThat(seen, containsInAnyOrder("dev:[\"sub-builders\"]", "lead:[\"team-a-leads\"]"));
  }

  @Test
  void foldersAndMatchingItemsStayInsideTheFolder() throws Exception {
    Page folders = request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getFolders?query=team");
    assertThat(JSONObject.fromObject(folders.getWebResponse().getContentAsString()).getJSONArray("folders"),
        contains("TeamA", "TeamA/Sub"));
    Page items = request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getItemsInFolder?folder=TeamA&maxItems=10");
    JSONObject json = JSONObject.fromObject(items.getWebResponse().getContentAsString());
    assertThat(json.getJSONArray("matchingJobs"), contains("TeamA", "TeamA/Sub", "TeamA/Sub/app"));
    assertEquals(3, json.getInt("itemCount"));
    Page limited = request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getItemsInFolder?folder=TeamA&maxItems=2");
    json = JSONObject.fromObject(limited.getWebResponse().getContentAsString());
    assertEquals(2, json.getJSONArray("matchingJobs").size());
    assertEquals(3, json.getInt("itemCount"));
    for (String outside : List.of("TeamA-old", "TeamB", "")) {
      assertEquals(400, request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getItemsInFolder?folder=" + outside
          + "&maxItems=10").getWebResponse().getStatusCode());
    }
  }

  @Test
  void regularExpressionsAreNotEvaluatedFromAFolder() throws Exception {
    assertEquals(404, request("lead", HttpMethod.GET, "job/TeamA/role-strategy/getMatchingJobs?pattern=.*&maxJobs=10")
        .getWebResponse().getStatusCode());
  }

  @Test
  void subFolderAdminCannotManageTheParentFolder() throws Exception {
    rbas.doAddFolderRole("sub-leads", CONFIGURE_ON_TEAM_A, "false", "TeamA/Sub", "");
    rbas.doAssignUserRole("projectRoles", "sub-leads", "sublead");
    grantReadOnTeamA("sublead");

    assertEquals(403, addRole("sublead", "TeamA", "x", "TeamA/Sub", Item.BUILD.getId()));
    assertEquals(400, addRole("sublead", "TeamA/job/Sub", "x", "TeamA", Item.BUILD.getId()));
    assertEquals(200, addRole("sublead", "TeamA/job/Sub", "x", "TeamA/Sub", Item.BUILD.getId()));
    // team-a-leads is scoped to TeamA, so it is outside TeamA/Sub.
    assertEquals(403, post("sublead", "job/TeamA/job/Sub/role-strategy/assignUserRole", "type", "projectRoles",
        "roleName", "team-a-leads", "user", "sublead"));
  }

  @Test
  void requiresConfigureOnTheFolder() throws Exception {
    grantReadOnTeamA("dev");
    assertEquals(403, request("dev", HttpMethod.GET, "job/TeamA/role-strategy/").getWebResponse().getStatusCode());
    assertEquals(403, request("dev", HttpMethod.GET, "job/TeamA/role-strategy/manage-roles").getWebResponse()
        .getStatusCode());
    assertEquals(403, addRole("dev", "TeamA", "x", "TeamA", Item.READ.getId()));
    // lead cannot even see TeamB.
    assertThat(addRole("lead", "TeamB", "x", "TeamB", Item.READ.getId()), anyOf(is(403), is(404)));
    assertNull(itemRoles().getRole("x"));
  }

  @Test
  void pagesRenderForTheFolderAdminAndShowOnlyRolesInScope() throws Exception {
    rbas.doAddFolderRole("sub-deleters", Item.DELETE.getId(), "false", "TeamA/Sub", "");
    JenkinsRule.WebClient wc = j.createWebClient().login("lead");
    wc.getOptions().setJavaScriptEnabled(false);

    HtmlPage folderPage = wc.goTo("job/TeamA/");
    assertNotNull(folderPage.getAnchorByHref(j.contextPath + "/job/TeamA/role-strategy"), "sidebar link");

    HtmlPage manage = wc.goTo("job/TeamA/role-strategy/manage-roles");
    JSONObject bootstrap = JSONObject.fromObject(
        manage.getElementById("manage-roles-root").getAttribute("data-bootstrap"));
    assertEquals("TeamA", bootstrap.getString("folderScope"));
    assertEquals(false, bootstrap.getJSONObject("globalRoles").getBoolean("visible"));
    List<String> roles = new ArrayList<>();
    for (Object o : bootstrap.getJSONObject("projectRoles").getJSONArray("roles")) {
      JSONObject role = (JSONObject) o;
      roles.add(role.getString("name") + "=" + role.getBoolean("canEdit"));
    }
    assertThat(roles, containsInAnyOrder("team-a-leads=true", "sub-deleters=false"));
    assertFalse(bootstrap.getJSONArray("grantablePermissionIds").contains(Item.DELETE.getId()));
    assertTrue(bootstrap.getJSONArray("grantablePermissionIds").contains(Item.BUILD.getId()));

    // Like the global page, the folder page opens on Assign Roles.
    HtmlPage assign = wc.goTo("job/TeamA/role-strategy/");
    JSONObject assignBootstrap = JSONObject.fromObject(
        assign.getElementById("assign-roles-root").getAttribute("data-bootstrap"));
    JSONArray assignRoles = assignBootstrap.getJSONObject("projectRoles").getJSONArray("roles");
    assertEquals(1, assignRoles.size());
    assertEquals("team-a-leads", assignRoles.getJSONObject(0).getString("name"));
  }

  @Test
  void noLinkForUsersWhoCannotConfigureTheFolder() throws Exception {
    grantReadOnTeamA("dev");
    JenkinsRule.WebClient wc = j.createWebClient().login("dev");
    HtmlPage folderPage = wc.goTo("job/TeamA/");
    assertThat(folderPage.getWebResponse().getContentAsString(), not(containsString("/job/TeamA/role-strategy")));
  }

  @Test
  void offUntilAnAdministratorOptsIn() throws Exception {
    assertFalse(new RoleBasedAuthorizationStrategy().isFolderRoleManagement());
    rbas.setFolderRoleManagement(false);

    assertEquals(404, request("lead", HttpMethod.GET, "job/TeamA/role-strategy/").getWebResponse().getStatusCode());
    assertEquals(404, addRole("lead", "TeamA", "x", "TeamA", Item.READ.getId()));
    JenkinsRule.WebClient wc = j.createWebClient().login("lead");
    assertThat(wc.goTo("job/TeamA/").getWebResponse().getContentAsString(),
        not(containsString("/job/TeamA/role-strategy")));
    assertNull(itemRoles().getRole("x"));
  }

  @Test
  void optInSurvivesSaveAndReloadAndIsOnlyStoredWhenEnabled() throws Exception {
    j.jenkins.save();
    Path config = j.jenkins.getRootDir().toPath().resolve("config.xml");
    assertThat(Files.readString(config, StandardCharsets.UTF_8),
        containsString("<folderRoleManagement>true</folderRoleManagement>"));
    j.jenkins.reload();
    assertTrue(((RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy()).isFolderRoleManagement());

    ((RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy()).setFolderRoleManagement(false);
    j.jenkins.save();
    assertThat(Files.readString(config, StandardCharsets.UTF_8), not(containsString("folderRoleManagement")));
    j.jenkins.reload();
    assertFalse(((RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy()).isFolderRoleManagement());
  }

  @Test
  void optInFromConfigureGlobalSecurityKeepsTheRoles() throws Exception {
    rbas.setFolderRoleManagement(false);
    // The test realm is not configurable, so saving the security form would replace it; use one the form keeps.
    HudsonPrivateSecurityRealm realm = new HudsonPrivateSecurityRealm(false, false, null);
    realm.createAccount("admin", "admin-password");
    j.jenkins.setSecurityRealm(realm);
    JenkinsRule.WebClient wc = j.createWebClient().login("admin", "admin-password");
    HtmlForm form = wc.goTo("configureSecurity").getFormByName("config");
    form.getInputByName("_.folderRoleManagement").setChecked(true);
    j.submit(form);

    RoleBasedAuthorizationStrategy strategy = (RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy();
    assertTrue(strategy.isFolderRoleManagement());
    assertNotNull(strategy.getRoleMap(RoleType.Project).getRole("team-a-leads"));

    form = wc.goTo("configureSecurity").getFormByName("config");
    form.getInputByName("_.folderRoleManagement").setChecked(false);
    j.submit(form);
    assertFalse(((RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy()).isFolderRoleManagement());
  }

  @Test
  void notAvailableWithAnotherAuthorizationStrategy() throws Exception {
    j.jenkins.setAuthorizationStrategy(new FullControlOnceLoggedInAuthorizationStrategy());
    assertEquals(404, request("lead", HttpMethod.GET, "job/TeamA/role-strategy/").getWebResponse().getStatusCode());
  }
}
