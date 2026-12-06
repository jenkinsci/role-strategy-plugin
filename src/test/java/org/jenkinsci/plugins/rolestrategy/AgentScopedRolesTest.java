package org.jenkinsci.plugins.rolestrategy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.jenkinsci.plugins.rolestrategy.PermissionAssert.assertHasNoPermission;
import static org.jenkinsci.plugins.rolestrategy.PermissionAssert.assertHasPermission;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Computer;
import hudson.model.Failure;
import hudson.model.Node;
import hudson.model.User;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.util.NameValuePair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * Agent roles scoped to a list of agents rather than a pattern: a role applies to exactly the listed agents, the model
 * of the Folder-based Authorization Strategy plugin's agent roles.
 */
@WithJenkins
class AgentScopedRolesTest {

  private JenkinsRule j;
  private RoleBasedAuthorizationStrategy rbas;
  private Node linux1;
  private Node linux10;
  private Node windows;

  @BeforeEach
  void setUp(JenkinsRule j) throws Exception {
    this.j = j;
    JenkinsRule.DummySecurityRealm realm = j.createDummySecurityRealm();
    realm.addGroups("alice", "linux-team");
    j.jenkins.setSecurityRealm(realm);
    rbas = new RoleBasedAuthorizationStrategy();
    j.jenkins.setAuthorizationStrategy(rbas);
    j.jenkins.setCrumbIssuer(null);

    linux1 = j.createSlave("linux-1", null, null);
    // Shares the name prefix with linux-1; a role on linux-1 must not reach it.
    linux10 = j.createSlave("linux-10", null, null);
    windows = j.createSlave("windows", null, null);

    rbas.doAddRole("globalRoles", "admin", Jenkins.ADMINISTER.getId(), "false", "", "");
    rbas.doAssignUserRole("globalRoles", "admin", "admin");
    rbas.doAddRole("globalRoles", "read", Jenkins.READ.getId(), "false", "", "");
    rbas.doAssignGroupRole("globalRoles", "read", "authenticated");
  }

  private void addLinuxBuildersRole() throws Exception {
    rbas.doAddAgentScopedRole("linux-builders", Computer.BUILD.getId(), "false", "linux-1");
    rbas.doAssignGroupRole("slaveRoles", "linux-builders", "linux-team");
  }

  @Test
  void grantsPermissionsOnTheListedAgentsOnly() throws Exception {
    addLinuxBuildersRole();
    User alice = User.getById("alice", true);
    User bob = User.getById("bob", true);

    assertHasPermission(alice, Computer.BUILD, linux1, linux1.toComputer());
    assertHasNoPermission(alice, Computer.BUILD, linux10, linux10.toComputer(), windows, j.jenkins.toComputer());
    assertHasNoPermission(bob, Computer.BUILD, linux1, linux1.toComputer());
  }

  @Test
  void survivesSaveAndReloadAndKeepsAnEquivalentPatternForOlderVersions() throws Exception {
    addLinuxBuildersRole();
    j.jenkins.save();

    String xml = Files.readString(j.jenkins.getRootDir().toPath().resolve("config.xml"), StandardCharsets.UTF_8);
    assertThat(xml, containsString("<agent>linux-1</agent>"));
    // Versions that do not know about agent lists fall back to this equivalent pattern.
    assertThat(xml, containsString("pattern=\"^(?:" + Pattern.quote("linux-1") + ")$\""));
    // Older readers expect permissions then sids, and skip any child after them.
    int roleStart = xml.indexOf("<role name=\"linux-builders\"");
    int sids = xml.indexOf("<assignedSIDs>", roleStart);
    int agents = xml.indexOf("<agents>", roleStart);
    int roleEnd = xml.indexOf("</role>", roleStart);
    assertTrue(roleStart >= 0 && sids > roleStart && agents > sids && agents < roleEnd,
        "agents must be the last child of the role element");

    j.jenkins.reload();
    RoleBasedAuthorizationStrategy reloaded = (RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy();
    Role role = reloaded.getRoleMap(RoleType.Slave).getRole("linux-builders");
    assertNotNull(role);
    assertThat(role.getAgents(), contains("linux-1"));
    assertThat(reloaded.getRoleMap(RoleType.Slave).getSidEntriesForRole("linux-builders"),
        contains(new PermissionEntry(AuthorizationType.GROUP, "linux-team")));

    User alice = User.getById("alice", true);
    assertHasPermission(alice, Computer.BUILD, j.jenkins.getNode("linux-1"));
    assertHasNoPermission(alice, Computer.BUILD, j.jenkins.getNode("linux-10"));
  }

  @Test
  void patternAgentRolesLoadUnchanged() throws Exception {
    rbas.doAddRole("slaveRoles", "by-pattern", Computer.BUILD.getId(), "false", "linux-.*", "");
    j.jenkins.save();
    String xml = Files.readString(j.jenkins.getRootDir().toPath().resolve("config.xml"), StandardCharsets.UTF_8);
    assertThat(xml, not(containsString("<agents>")));

    j.jenkins.reload();
    Role role = ((RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy()).getRoleMap(RoleType.Slave)
        .getRole("by-pattern");
    assertNotNull(role);
    assertFalse(role.isAgentScoped());
    assertEquals("linux-.*", role.getPattern().pattern());
  }

  private Page post(String user, String endpoint, NameValuePair... params) throws Exception {
    JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
    wc.login(user, user);
    WebRequest request = new WebRequest(new URL(j.getURL(), "role-strategy/strategy/" + endpoint), HttpMethod.POST);
    request.setRequestParameters(List.of(params));
    return wc.getPage(request);
  }

  private Page get(String user, String endpointAndQuery) throws Exception {
    JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
    wc.login(user, user);
    return wc.goTo("role-strategy/strategy/" + endpointAndQuery, "application/json");
  }

  @Test
  void addAgentScopedRoleOverRest() throws Exception {
    Page page = post("admin", "addAgentScopedRole",
        new NameValuePair("roleName", "linux-builders"),
        new NameValuePair("permissionIds", Computer.BUILD.getId()),
        new NameValuePair("overwrite", "false"),
        new NameValuePair("agents", "linux-1\r\n linux-10 \n"));
    assertEquals(200, page.getWebResponse().getStatusCode());

    Role role = rbas.getRoleMap(RoleType.Slave).getRole("linux-builders");
    assertNotNull(role);
    assertThat(role.getAgents(), contains("linux-1", "linux-10"));
    assertThat(role.getPermissions(), contains(Computer.BUILD));

    JSONObject json = JSONObject.fromObject(
        get("admin", "getRole?type=slaveRoles&roleName=linux-builders").getWebResponse().getContentAsString());
    assertThat(json.getJSONArray("agents"), contains("linux-1", "linux-10"));
  }

  @Test
  void addAgentScopedRoleKeepsAssignmentsWhenOverwriting() throws Exception {
    addLinuxBuildersRole();
    Page page = post("admin", "addAgentScopedRole",
        new NameValuePair("roleName", "linux-builders"),
        new NameValuePair("permissionIds", Computer.BUILD.getId()),
        new NameValuePair("overwrite", "true"),
        new NameValuePair("agents", "windows"));
    assertEquals(200, page.getWebResponse().getStatusCode());

    assertThat(rbas.getRoleMap(RoleType.Slave).getRole("linux-builders").getAgents(), contains("windows"));
    User alice = User.getById("alice", true);
    assertHasPermission(alice, Computer.BUILD, windows);
    assertHasNoPermission(alice, Computer.BUILD, linux1);
  }

  @Test
  void addAgentScopedRoleRejectsMissingAgentsAndNonAdmins() throws Exception {
    Page blank = post("admin", "addAgentScopedRole",
        new NameValuePair("roleName", "r"),
        new NameValuePair("permissionIds", Computer.BUILD.getId()),
        new NameValuePair("overwrite", "false"),
        new NameValuePair("agents", " \n\n"));
    assertEquals(400, blank.getWebResponse().getStatusCode());

    Page forbidden = post("alice", "addAgentScopedRole",
        new NameValuePair("roleName", "r"),
        new NameValuePair("permissionIds", Computer.BUILD.getId()),
        new NameValuePair("overwrite", "false"),
        new NameValuePair("agents", "linux-1"));
    assertEquals(403, forbidden.getWebResponse().getStatusCode());
    assertNull(rbas.getRoleMap(RoleType.Slave).getRole("r"));
  }

  @Test
  void listsAgentsForThePicker() throws Exception {
    JSONObject all = JSONObject.fromObject(get("admin", "getAgents?query=&max=100").getWebResponse().getContentAsString());
    assertThat(all.getJSONArray("agents"), contains("linux-1", "linux-10", "windows"));
    assertEquals(3, all.getInt("count"));

    JSONObject filtered = JSONObject.fromObject(get("admin", "getAgents?query=LINUX&max=1").getWebResponse().getContentAsString());
    assertThat(filtered.getJSONArray("agents"), contains("linux-1"));
    assertEquals(2, filtered.getInt("count"));

    JSONObject defaultLimit = JSONObject.fromObject(get("admin", "getAgents?query=win").getWebResponse().getContentAsString());
    assertThat(defaultLimit.getJSONArray("agents"), contains("windows"));

    JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
    wc.login("alice", "alice");
    assertEquals(403, wc.goTo("role-strategy/strategy/getAgents?query=&max=10", null).getWebResponse().getStatusCode());
  }

  /** Form data as the legacy role management form posts it; reading it consumes the {@code agents} key. */
  private static JSONObject legacyForm(String type, String agents) {
    JSONObject role = new JSONObject();
    role.put(Computer.BUILD.getId(), true);
    role.put("agents", agents);
    JSONObject data = new JSONObject();
    data.put("linux-builders", role);
    JSONObject roles = new JSONObject();
    roles.put("data", data);
    JSONObject form = new JSONObject();
    form.put(type, roles);
    return form;
  }

  @Test
  void legacyFormSubmitKeepsAgentRolesAndRejectsAnEmptyAgentList() {
    RoleBasedAuthorizationStrategy submitted = (RoleBasedAuthorizationStrategy) RoleBasedAuthorizationStrategy.DESCRIPTOR
        .newInstance((StaplerRequest2) null, legacyForm(RoleBasedAuthorizationStrategy.SLAVE, "linux-1\nwindows"));
    assertThat(submitted.getRoleMap(RoleType.Slave).getRole("linux-builders").getAgents(),
        contains("linux-1", "windows"));

    Failure failure = assertThrows(Failure.class, () -> RoleBasedAuthorizationStrategy.DESCRIPTOR
        .newInstance((StaplerRequest2) null, legacyForm(RoleBasedAuthorizationStrategy.SLAVE, " ")));
    assertThat(failure.getMessage(), containsString("at least one agent"));
  }
}
