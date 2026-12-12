package org.jenkinsci.plugins.rolestrategy.playwright.helpers;

import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import java.io.IOException;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Shared setup for the Playwright UI tests.
 */
public final class UITestHelper {

  private UITestHelper() {}

  /** Log in to Jenkins as admin via the Playwright browser. */
  public static void loginAsAdmin(Page page, String baseUrl) {
    loginAs(page, baseUrl, "admin");
  }

  /** Log in to Jenkins via the Playwright browser; the dummy security realm takes the user name as password. */
  public static void loginAs(Page page, String baseUrl, String user) {
    page.navigate(baseUrl + "login");
    page.locator("input[name='j_username']").fill(user);
    page.locator("input[name='j_password']").fill(user);
    page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Sign in")).click();
    page.waitForURL(baseUrl + "**");
  }

  /**
   * Configure Jenkins with a dummy security realm and a role-based authorization strategy.
   * Seeded with permission templates, the templates UI test relies on:
   *
   * <ul>
   *   <li>{@code dev-template} — Item Read + Build, referenced by an item role so it is "in use"</li>
   *   <li>{@code empty-template} — no permissions (non-expandable card)</li>
   * </ul>
   */
  public static RoleBasedAuthorizationStrategy setupRbasWithTemplates(JenkinsRule j) throws IOException {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    RoleBasedAuthorizationStrategy rbas = new RoleBasedAuthorizationStrategy();
    j.jenkins.setAuthorizationStrategy(rbas);

    rbas.doAddRole("globalRoles", "admin",
        "hudson.model.Hudson.Administer", "false", "", "");
    rbas.doAssignUserRole("globalRoles", "admin", "admin");

    rbas.doAddTemplate("dev-template",
        "hudson.model.Item.Read,hudson.model.Item.Build", false);
    rbas.doAddTemplate("empty-template", "", false);

    // An item role referencing dev-template marks it as "in use".
    rbas.doAddRole("projectRoles", "templated-role", "", "false", "tmpl-.*", "dev-template");

    return rbas;
  }

  /**
   * The template seed plus one role per type, as the Manage Roles UI test expects.
   *
   * <ul>
   *   <li>{@code readers}: global role with Overall Read</li>
   *   <li>{@code dev-role}: item role on {@code dev-.*}</li>
   *   <li>{@code agent-role}: agent role on {@code agent-.*}</li>
   * </ul>
   */
  public static RoleBasedAuthorizationStrategy setupRbasWithRoles(JenkinsRule j) throws IOException {
    RoleBasedAuthorizationStrategy rbas = setupRbasWithTemplates(j);

    rbas.doAddRole("globalRoles", "readers", "hudson.model.Hudson.Read", "false", "", "");
    rbas.doAddRole("projectRoles", "dev-role",
        "hudson.model.Item.Read,hudson.model.Item.Build", "false", "dev-.*", "");
    rbas.doAddRole("slaveRoles", "agent-role",
        "hudson.model.Computer.Connect", "false", "agent-.*", "");

    return rbas;
  }

  /**
   * The role seed plus the sid assignments the Assign Roles UI test expects.
   *
   * <ul>
   *   <li>{@code alice}: user assigned to the {@code readers} global role and the {@code agent-role} agent role</li>
   *   <li>{@code devs}: group assigned to the {@code dev-role} item role</li>
   *   <li>{@code legacy}: ambiguous (EITHER) entry on the {@code readers} global role</li>
   * </ul>
   */
  @SuppressWarnings("deprecation")
  public static RoleBasedAuthorizationStrategy setupRbasWithAssignments(JenkinsRule j) throws IOException {
    RoleBasedAuthorizationStrategy rbas = setupRbasWithRoles(j);

    rbas.doAssignUserRole("globalRoles", "readers", "alice");
    rbas.doAssignUserRole("slaveRoles", "agent-role", "alice");
    rbas.doAssignGroupRole("projectRoles", "dev-role", "devs");
    // A legacy ambiguous entry, to exercise the warning badge and migration.
    rbas.doAssignRole("globalRoles", "readers", "legacy");

    return rbas;
  }
}
