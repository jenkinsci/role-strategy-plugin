package org.jenkinsci.plugins.rolestrategy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import hudson.model.ListView;
import hudson.model.User;
import hudson.security.ACL;
import hudson.util.FormValidation;
import java.util.Arrays;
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
import org.springframework.security.access.AccessDeniedException;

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

  private static boolean includes(String user, String... roles) {
    return new RolesViewAudience(List.of(roles)).includes(User.getById(user, false).impersonate2());
  }

  @Test
  void matchesRolesAsPermissionChecksDo() {
    // Assigned to the user and through a group, whatever the case of the assignment
    assertTrue(includes("alice", "platform, dev"));
    assertTrue(includes("bob", "tests"));
    assertFalse(includes("alice", "tests"));
    assertFalse(includes("bob", "platform, dev"));
    // Any of several roles, global or item
    assertTrue(includes("bob", "admin", " tests ", ""));
    assertTrue(includes("carol", "reader"));
    // Entries that can be a user or a group
    assertTrue(includes("carol", "legacy"));
    assertFalse(includes("bob", "legacy"));
    // Roles for anonymous are for everyone
    assertTrue(includes("alice", "public"));
    assertTrue(new RolesViewAudience(List.of("public")).includes(Jenkins.ANONYMOUS2));
    assertFalse(new RolesViewAudience(List.of("reader")).includes(Jenkins.ANONYMOUS2));
    // Not agent roles, missing roles or no roles
    assertFalse(includes("alice", "agents"));
    assertFalse(includes("alice", "missing"));
    assertFalse(includes("alice"));
  }

  @Test
  void includesNobodyWithAnotherStrategy() {
    jenkinsRule.jenkins.setAuthorizationStrategy(new hudson.security.FullControlOnceLoggedInAuthorizationStrategy());
    assertFalse(includes("alice", "platform, dev"));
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
      ((HtmlTextArea) form.querySelector("textarea[name='_.roles']")).setText("platform, dev\r\n tests \n\nplatform, dev");
      jenkinsRule.submit(form);
    }
    PinnedByDefaultViewProperty property =
        jenkinsRule.jenkins.getView("Platform").getProperties().get(PinnedByDefaultViewProperty.class);
    assertEquals(List.of("platform, dev", "tests"), ((RolesViewAudience) property.getAudience()).getNames());

    assertEquals(List.of("Recent", "All", "Platform"), tabs("alice"));
    assertEquals(List.of("Recent", "All", "Platform"), tabs("bob"));
    assertEquals(List.of("Recent", "All"), tabs("carol"));
  }

  private List<String> tabs(String user) throws Exception {
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login(user)) {
      HtmlPage page = wc.goTo("");
      return page.querySelectorAll("[data-testid=dashboard-tabs] a").stream()
          .map(n -> ((DomElement) n).getTextContent().trim()).toList();
    }
  }

  @Test
  void keepsNamesInOrderWithoutBlanksOrRepeats() {
    RolesViewAudience audience = new RolesViewAudience(Arrays.asList(" tests", null, "", "admin", "tests "));
    assertEquals(List.of("tests", "admin"), audience.getNames());
    assertEquals("tests\nadmin", audience.getRoles());
    assertEquals(List.of(), new RolesViewAudience(null).getNames());
  }

  @Test
  void validatesRoles() throws Exception {
    ListView view = new ListView("Platform");
    jenkinsRule.jenkins.addView(view);
    RolesViewAudience.DescriptorImpl descriptor = jenkinsRule.jenkins.getDescriptorByType(RolesViewAudience.DescriptorImpl.class);
    FormValidation none = descriptor.doCheckRoles(view, " \n");
    assertEquals(FormValidation.Kind.WARNING, none.kind);
    assertThat(none.getMessage(), containsString("No role is chosen"));
    assertEquals(FormValidation.Kind.OK, descriptor.doCheckRoles(view, "admin\ntests").kind);
    FormValidation unknown = descriptor.doCheckRoles(view, "agents");
    assertEquals(FormValidation.Kind.WARNING, unknown.kind);
    assertThat(unknown.getMessage(), containsString("No global or item role"));
    // Those who cannot see the roles are told that the names are not checked, rather than whether a role exists
    try (var ignored = ACL.as2(User.getById("carol", false).impersonate2())) {
      assertEquals(FormValidation.Kind.WARNING, descriptor.doCheckRoles(view, "").kind);
      FormValidation unchecked = descriptor.doCheckRoles(view, "agents");
      assertEquals(FormValidation.Kind.WARNING, unchecked.kind);
      assertThat(unchecked.getMessage(), containsString("cannot see all global and item roles: agents"));
    }
    try (var ignored = ACL.as2(User.getById("alice", false).impersonate2())) {
      assertThrows(AccessDeniedException.class, () -> descriptor.doCheckRoles(view, "agents"));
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
      // Choosing roles for a user's own views takes administering Jenkins
      assertEquals(List.of("platform, dev"), names(wc, "me/my-views/view/all/" + search + "FORM"));
    }
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("carol")) {
      // Can configure views, but not see roles
      assertEquals(List.of(), names(wc, "view/Platform/" + search));
      // Anyone can configure their own views, which is not enough
      wc.assertFails("me/my-views/view/all/" + search, 403);
    }
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login("alice")) {
      wc.assertFails("view/Platform/" + search, 403);
      wc.assertFails("me/my-views/view/all/" + search, 403);
    }
  }

  @Test
  void tellsThoseWhoCannotSeeTheRolesWhyNoneMatch() throws Exception {
    jenkinsRule.jenkins.addView(new ListView("Platform"));
    assertEquals("No matching roles", noRolesMessage("admin"));
    assertEquals("No matching roles that you can see. Type the name of a role in full to add it.", noRolesMessage("carol"));
  }

  private String noRolesMessage(String user) throws Exception {
    try (JenkinsRule.WebClient wc = jenkinsRule.createWebClient().login(user)) {
      HtmlForm form = wc.goTo("view/Platform/configure").getFormByName("viewConfig");
      form.getInputByName("jenkins-model-dashboard-PinnedByDefaultViewProperty").click();
      wc.waitForBackgroundJavaScript(10_000);
      HtmlSelect select = form.querySelector("select.dropdownList");
      select.setSelectedAttribute(select.getOptionByText("Users with roles"), true);
      wc.waitForBackgroundJavaScript(10_000);
      DomElement search = form.querySelector("auth-commons-principal-search[type=ROLE]");
      // The search shows its no-results-message, if it has one, rather than the message for roles
      return search.getAttribute(search.hasAttribute("no-results-message") ? "no-results-message" : "data-message-no-roles");
    }
  }

  private static List<String> names(JenkinsRule.WebClient wc, String path) throws Exception {
    return JSONObject.fromObject(wc.goTo(path, "application/json").getWebResponse().getContentAsString())
        .getJSONArray("results").stream().map(r -> ((JSONObject) r).getString("sid")).toList();
  }
}
