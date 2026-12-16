package org.jenkinsci.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import hudson.model.ListView;
import hudson.model.User;
import hudson.util.FormValidation;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jenkins.model.Jenkins;
import jenkins.model.dashboard.PinnedByDefaultViewProperty;
import jenkins.model.experimentalflags.UserExperimentalFlagsProperty;
import net.sf.json.JSONObject;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlSelect;
import org.htmlunit.html.HtmlTextArea;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.JenkinsRule.DummySecurityRealm;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class RolesViewAudienceTest {

  private JenkinsRule jenkinsRule;

  @BeforeEach
  void setup(JenkinsRule jenkinsRule) throws Exception {
    this.jenkinsRule = jenkinsRule;
    DummySecurityRealm realm = jenkinsRule.createDummySecurityRealm();
    realm.addGroups("bob", "testers");
    jenkinsRule.jenkins.setSecurityRealm(realm);
    jenkinsRule.jenkins.setAuthorizationStrategy(new RoleBasedAuthorizationStrategy(Map.of(
        RoleBasedAuthorizationStrategy.GLOBAL, roles(Map.of(
            role("admin", ".*", "hudson.model.Hudson.Administer"), Set.of(PermissionEntry.user("admin")),
            role("reader", ".*", "hudson.model.Hudson.Read", "hudson.model.View.Read"), Set.of(PermissionEntry.group("authenticated")),
            role("configurer", ".*", "hudson.model.View.Configure"), Set.of(PermissionEntry.user("carol")),
            role("legacy", ".*"), Set.of(new PermissionEntry(AuthorizationType.EITHER, "carol")),
            role("public", ".*"), Set.of(PermissionEntry.user("anonymous")))),
        RoleBasedAuthorizationStrategy.PROJECT, roles(Map.of(
            role("platform, dev", "platform/.*"), Set.of(PermissionEntry.user("Alice")),
            role("tests", "test.*"), Set.of(PermissionEntry.group("Testers")))),
        RoleBasedAuthorizationStrategy.SLAVE, roles(Map.of(
            role("agents", ".*"), Set.of(PermissionEntry.user("alice")))))));
    for (String user : List.of("admin", "alice", "bob", "carol")) {
      User.getById(user, true).addProperty(new UserExperimentalFlagsProperty(Map.of("new-dashboard-page.flag", "true")));
    }
  }

  private static Role role(String name, String pattern, String... permissions) {
    return new Role(name, pattern, Set.of(permissions), "");
  }

  private static RoleMap roles(Map<Role, Set<PermissionEntry>> roles) {
    return new RoleMap(new TreeMap<>(roles));
  }

  private static boolean includes(String roles, String user) {
    return new RolesViewAudience(roles).includes(User.getById(user, false).impersonate2());
  }

  @Test
  void matchesRolesAsPermissionChecksDo() {
    // Assigned to the user and through a group, whatever the case of the assignment
    assertTrue(includes("platform, dev", "alice"));
    assertTrue(includes("tests", "bob"));
    assertFalse(includes("tests", "alice"));
    assertFalse(includes("platform, dev", "bob"));
    // Any of several roles, global or item
    assertTrue(includes("admin\n tests \n\n", "bob"));
    assertTrue(includes("reader", "carol"));
    // Entries that can be a user or a group
    assertTrue(includes("legacy", "carol"));
    assertFalse(includes("legacy", "bob"));
    // Roles for anonymous are for everyone
    assertTrue(includes("public", "alice"));
    assertTrue(new RolesViewAudience("public").includes(Jenkins.ANONYMOUS2));
    assertFalse(new RolesViewAudience("reader").includes(Jenkins.ANONYMOUS2));
    // Not agent roles, missing roles or no roles
    assertFalse(includes("agents", "alice"));
    assertFalse(includes("missing", "alice"));
    assertFalse(includes("", "alice"));
  }

  @Test
  void includesNobodyWithAnotherStrategy() {
    jenkinsRule.jenkins.setAuthorizationStrategy(new hudson.security.FullControlOnceLoggedInAuthorizationStrategy());
    assertFalse(includes("platform, dev", "alice"));
  }

  @Test
  void pinsTheViewForSignedInUsersWithTheRole() throws Exception {
    jenkinsRule.jenkins.addView(new ListView("Platform"));
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("admin")) {
      HtmlForm form = wc.goTo("view/Platform/configure").getFormByName("viewConfig");
      form.getInputByName("jenkins-model-dashboard-PinnedByDefaultViewProperty").click();
      wc.waitForBackgroundJavaScript(10_000);
      HtmlSelect select = form.querySelector("select.dropdownList");
      select.setSelectedAttribute(select.getOptionByText("Users with roles"), true);
      wc.waitForBackgroundJavaScript(10_000);
      ((HtmlTextArea) form.querySelector("textarea[name='_.roles']")).setText("platform, dev");
      jenkinsRule.submit(form);
    }
    PinnedByDefaultViewProperty property =
        jenkinsRule.jenkins.getView("Platform").getProperties().get(PinnedByDefaultViewProperty.class);
    assertEquals("platform, dev", ((RolesViewAudience) property.getAudience()).getRoles());

    assertEquals(List.of("Recent", "All", "Platform"), tabs("alice"));
    assertEquals(List.of("Recent", "All"), tabs("bob"));
  }

  private List<String> tabs(String user) throws Exception {
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login(user)) {
      HtmlPage page = wc.goTo("");
      return page.querySelectorAll("[data-testid=dashboard-tabs] a").stream()
          .map(n -> ((DomElement) n).getTextContent().trim()).toList();
    }
  }

  @Test
  void validatesRoles() {
    RolesViewAudience.DescriptorImpl descriptor = jenkinsRule.jenkins.getDescriptorByType(RolesViewAudience.DescriptorImpl.class);
    assertEquals(FormValidation.Kind.OK, descriptor.doCheckRoles("").kind);
    assertEquals(FormValidation.Kind.OK, descriptor.doCheckRoles("admin\ntests").kind);
    assertEquals(FormValidation.Kind.WARNING, descriptor.doCheckRoles("agents").kind);
    // Whether a role exists is only told to those who can see the roles
    try (var ignored = hudson.security.ACL.as2(User.getById("alice", false).impersonate2())) {
      assertEquals(FormValidation.Kind.OK, descriptor.doCheckRoles("agents").kind);
    }
  }

  @Test
  void searchesTheRolesTheUserCanSee() throws Exception {
    jenkinsRule.jenkins.addView(new ListView("Platform"));
    String search = "descriptorByName/org.jenkinsci.plugins.rolestrategy.RolesViewAudience/searchRoles?q=";
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("admin")) {
      // Everything before anything is typed, leaving out agent roles
      assertEquals(List.of("admin", "configurer", "legacy", "platform, dev", "public", "reader", "tests"),
          names(wc, "view/Platform/" + search));
      assertEquals(List.of("platform, dev"), names(wc, "view/Platform/" + search + "FORM"));
    }
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("carol")) {
      // Can configure views, but not see roles
      assertEquals(List.of(), names(wc, "view/Platform/" + search));
    }
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("alice")) {
      wc.assertFails("view/Platform/" + search, 403);
    }
  }

  private static List<String> names(JenkinsRule.WebClient wc, String path) throws Exception {
    return JSONObject.fromObject(wc.goTo(path, "application/json").getWebResponse().getContentAsString())
        .getJSONArray("results").stream().map(r -> ((JSONObject) r).getString("sid")).toList();
  }
}
