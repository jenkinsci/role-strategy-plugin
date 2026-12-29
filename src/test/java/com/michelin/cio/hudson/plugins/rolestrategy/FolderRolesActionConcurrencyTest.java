package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Item;
import hudson.security.Permission;
import java.net.URL;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.util.NameValuePair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * A change from a folder is checked and made as one step, so neither a role nor the folder administrator's own
 * permissions can change between the check and the change: a role replaced in between with one the folder
 * administrator could not have changed is not changed, and permissions revoked in between are not handed out.
 */
@WithJenkins
class FolderRolesActionConcurrencyTest {

  private JenkinsRule j;
  private RoleBasedAuthorizationStrategy rbas;

  @BeforeEach
  void setUp(JenkinsRule j) throws Exception {
    this.j = j;
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    rbas = new RoleBasedAuthorizationStrategy();
    rbas.setFolderRoleManagement(true);
    j.jenkins.setAuthorizationStrategy(rbas);
    j.jenkins.setCrumbIssuer(null);
    j.jenkins.createProject(Folder.class, "TeamA").createProject(Folder.class, "Sub");

    rbas.doAddRole("globalRoles", "read", Jenkins.READ.getId(), "false", "", "");
    rbas.doAssignGroupRole("globalRoles", "read", "authenticated");
    rbas.doAddFolderRole("team-a-leads", String.join(",", Item.READ.getId(), Item.DISCOVER.getId(),
        Item.CONFIGURE.getId(), Item.BUILD.getId()), "false", "TeamA", "");
    rbas.doAssignUserRole("projectRoles", "team-a-leads", "lead");
    rbas.doAddFolderRole("sub-builders", Item.BUILD.getId(), "false", "TeamA/Sub", "");
  }

  @Test
  void assignmentDoesNotLandOnARoleReplacedWhileItWaited() throws Exception {
    // An administrator replaces the role with one granting Delete, which lead does not hold.
    assertEquals(403, assignToDevWhile(() -> replaceRole("sub-builders", "TeamA/Sub", Item.DELETE)));
    assertDevNotAssigned();
  }

  @Test
  void assignmentIsRefusedWhenTheCallerLostThePermissionWhileItWaited() throws Exception {
    // An administrator takes Build away from lead, so lead can no longer hand it out.
    assertEquals(403, assignToDevWhile(() -> replaceRole("team-a-leads", "TeamA", Item.READ, Item.DISCOVER,
        Item.CONFIGURE)));
    assertDevNotAssigned();
  }

  @Test
  void assignmentIsRefusedWhenTheCallerLostConfigureWhileItWaited() throws Exception {
    assertEquals(403, assignToDevWhile(() -> replaceRole("team-a-leads", "TeamA", Item.READ, Item.DISCOVER,
        Item.BUILD)));
    assertDevNotAssigned();
  }

  /** Sends lead's request to assign sub-builders to dev, and makes the change while the request waits for the lock. */
  private int assignToDevWhile(Runnable change) throws Exception {
    RoleMap roleMap = rbas.getRoleMap(RoleType.Project);
    CompletableFuture<Integer> status = roleMap.withRoleLock(() -> {
      CompletableFuture<Integer> request = CompletableFuture.supplyAsync(() -> assignToDev());
      awaitRequestBlockedOnTheRoleLock();
      change.run();
      return request;
    });
    return status.get(60, TimeUnit.SECONDS);
  }

  /** Replaces the role with one on the folder granting the permissions, keeping its assignments. */
  private void replaceRole(String name, String folder, Permission... permissions) {
    RoleMap roleMap = rbas.getRoleMap(RoleType.Project);
    Role old = roleMap.getRole(name);
    Set<PermissionEntry> sids = Set.copyOf(roleMap.getSidEntriesForRole(name));
    roleMap.removeRole(old);
    roleMap.addRole(Role.forFolders(name, List.of(folder), Set.of(permissions), null, null), sids);
  }

  private void assertDevNotAssigned() {
    Set<PermissionEntry> sids = rbas.getRoleMap(RoleType.Project).getSidEntriesForRole("sub-builders");
    assertNotNull(sids);
    assertFalse(sids.contains(new PermissionEntry(AuthorizationType.USER, "dev")));
  }

  private int assignToDev() {
    try (JenkinsRule.WebClient wc = j.createWebClient()) {
      wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
      wc.login("lead");
      WebRequest request = new WebRequest(new URL(j.getURL(), "job/TeamA/role-strategy/assignUserRole"),
          HttpMethod.POST);
      request.setRequestParameters(List.of(new NameValuePair("type", "projectRoles"),
          new NameValuePair("roleName", "sub-builders"), new NameValuePair("user", "dev")));
      return wc.getPage(request).getWebResponse().getStatusCode();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Waits until a request thread serving the folder action is blocked on a lock, which the test holds. */
  private static void awaitRequestBlockedOnTheRoleLock() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (System.nanoTime() < deadline) {
      for (var entry : Thread.getAllStackTraces().entrySet()) {
        if (entry.getKey().getState() == Thread.State.BLOCKED && List.of(entry.getValue()).stream()
            .anyMatch(frame -> frame.getClassName().startsWith(FolderRolesAction.class.getName()))) {
          return;
        }
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    }
    throw new AssertionError("The request never waited for the role lock");
  }
}
