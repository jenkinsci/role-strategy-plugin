package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Item;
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
 * A change from a folder is checked and made as one step, so a role that someone else replaces in between with one the
 * folder administrator could not have changed is not changed.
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
    RoleMap roleMap = rbas.getRoleMap(RoleType.Project);
    CompletableFuture<Integer> status = roleMap.withRoleLock(() -> {
      CompletableFuture<Integer> request = CompletableFuture.supplyAsync(() -> assignToDev());
      awaitRequestBlockedOnTheRoleLock();
      // An administrator replaces the role with one granting Delete, which lead does not hold.
      Role old = roleMap.getRole("sub-builders");
      roleMap.removeRole(old);
      roleMap.addRole(Role.forFolders("sub-builders", List.of("TeamA/Sub"), Set.of(Item.DELETE), null, null),
          Set.of());
      return request;
    });

    assertEquals(403, status.get(60, TimeUnit.SECONDS));
    Set<PermissionEntry> sids = roleMap.getSidEntriesForRole("sub-builders");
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
