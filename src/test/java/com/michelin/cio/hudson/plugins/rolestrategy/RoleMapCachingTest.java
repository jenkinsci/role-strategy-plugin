package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.AbstractPasswordBasedSecurityRealm;
import hudson.security.GroupDetails;
import hudson.security.Permission;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.rolestrategy.Settings;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MemoryAssert;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

@WithJenkins
class RoleMapCachingTest {

  private static final PermissionEntry ALICE = new PermissionEntry(AuthorizationType.USER, "alice");

  @Test
  void disabledPermissionStopsCountingImmediately(JenkinsRule j) {
    Permission permission = RoleBasedAuthorizationStrategy.ITEM_ROLES_ADMIN;
    boolean enabled = permission.getEnabled();
    try {
      RoleMap map = new RoleMap(new TreeMap<>(Map.of(
          new Role("admins", Pattern.compile(".*"), Set.of(permission), null, null), Set.of(ALICE))));
      permission.setEnabled(true);
      assertTrue(map.hasPermission(ALICE, permission, RoleType.Global, null));

      permission.setEnabled(false);
      assertFalse(map.hasPermission(ALICE, permission, RoleType.Global, null));
    } finally {
      permission.setEnabled(enabled);
    }
  }

  @Test
  void permissionsAreGrantedThroughThePermissionsThatImplyThem(JenkinsRule j) {
    RoleMap admins = mapGranting(Jenkins.ADMINISTER);
    assertTrue(admins.hasPermission(ALICE, Item.BUILD, RoleType.Project, null));
    assertTrue(admins.hasPermission(ALICE, Item.CONFIGURE, RoleType.Project, null));

    RoleMap builders = mapGranting(Item.BUILD);
    assertTrue(builders.hasPermission(ALICE, Item.BUILD, RoleType.Project, null));
    assertFalse(builders.hasPermission(ALICE, Item.CONFIGURE, RoleType.Project, null));
  }

  @Test
  void dangerousPermissionsNeedAdminister(JenkinsRule j) {
    assertFalse(mapGranting(Jenkins.RUN_SCRIPTS).hasPermission(ALICE, Jenkins.RUN_SCRIPTS, RoleType.Global, null));
    assertTrue(mapGranting(Jenkins.ADMINISTER).hasPermission(ALICE, Jenkins.RUN_SCRIPTS, RoleType.Global, null));
  }

  private static RoleMap mapGranting(Permission permission) {
    return new RoleMap(new TreeMap<>(Map.of(
        new Role("role", Pattern.compile(".*"), Set.of(permission), null, null), Set.of(ALICE))));
  }

  @Test
  void matchingCacheIsReusedUntilSomethingChanges(JenkinsRule j) {
    Role role = new Role("builders", Pattern.compile("team/.*"), Set.of(Permission.READ), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of())));
    RoleMap matching = map.newMatchingRoleMap("team/job");
    assertSame(matching, map.newMatchingRoleMap("team/job"));

    map.assignRole(role, ALICE);
    assertNotSame(matching, map.newMatchingRoleMap("team/job"));
    assertTrue(grantedOnTeamJob(map, role).contains(ALICE));
  }

  /** Changes made directly to the sid sets from {@link RoleMap#getGrantedRolesEntries()} apply immediately. */
  @Test
  void directChangesToSidSetsApplyImmediately(JenkinsRule j) {
    PermissionEntry bob = new PermissionEntry(AuthorizationType.USER, "bob");
    Role role = new Role("builders", Pattern.compile("team/.*"), Set.of(Permission.READ), null, null);
    // One map built through the constructor and one through addRole, which keep their sids in different sets.
    RoleMap built = new RoleMap(new TreeMap<>(Map.of(role, Set.of())));
    RoleMap added = new RoleMap();
    added.addRole(role);
    for (RoleMap map : new RoleMap[] {built, added}) {
      Set<PermissionEntry> sids = map.getGrantedRolesEntries().get(role);
      grantedOnTeamJob(map, role);

      sids.add(ALICE);
      assertTrue(grantedOnTeamJob(map, role).contains(ALICE));
      sids.remove(ALICE);
      assertFalse(grantedOnTeamJob(map, role).contains(ALICE));
      sids.addAll(Set.of(ALICE, bob));
      assertTrue(grantedOnTeamJob(map, role).containsAll(Set.of(ALICE, bob)));
      sids.removeIf(ALICE::equals);
      assertFalse(grantedOnTeamJob(map, role).contains(ALICE));
      sids.retainAll(Set.of());
      assertFalse(grantedOnTeamJob(map, role).contains(bob));
      sids.add(ALICE);
      grantedOnTeamJob(map, role);
      sids.removeAll(Set.of(ALICE));
      assertFalse(grantedOnTeamJob(map, role).contains(ALICE));
      sids.add(ALICE);
      grantedOnTeamJob(map, role);
      sids.clear();
      assertFalse(grantedOnTeamJob(map, role).contains(ALICE));
    }

    built.getGrantedRolesEntries().get(role).add(ALICE);
    grantedOnTeamJob(built, role);
    Iterator<PermissionEntry> iterator = built.getGrantedRolesEntries().get(role).iterator();
    iterator.next();
    iterator.remove();
    assertFalse(grantedOnTeamJob(built, role).contains(ALICE));
  }

  /** A matching map is a {@link RoleMap} like any other, so changes to it invalidate what was derived from it. */
  @Test
  void changesToAMatchingMapApplyToMapsMatchedFromIt(JenkinsRule j) {
    Role role = new Role("builders", Pattern.compile("team/.*"), Set.of(Permission.READ), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of(ALICE))));
    RoleMap matching = map.newMatchingRoleMap("team/job");
    assertTrue(grantedOnTeamJob(matching, role).contains(ALICE));

    matching.unAssignRole(role, ALICE);
    assertFalse(grantedOnTeamJob(matching, role).contains(ALICE));
    matching.assignRole(role, ALICE);
    assertTrue(grantedOnTeamJob(matching, role).contains(ALICE));
    matching.getGrantedRolesEntries().get(role).clear();
    assertFalse(grantedOnTeamJob(matching, role).contains(ALICE));
  }

  /**
   * Clearing the cache does not discard a map that is still being built, so one built from the sids before a change
   * can be stored after it. The next lookup must not use it.
   */
  @Test
  void mapBuiltBeforeAChangeIsNotUsedAfterIt(JenkinsRule j) {
    Role role = new Role("builders", Pattern.compile("team/.*"), Set.of(Permission.READ), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of(ALICE))));
    RoleMap stale = map.newMatchingRoleMap("team/job", built -> {
      map.unAssignRole(role, ALICE);
      return built;
    });
    assertTrue(stale.getGrantedRolesEntries().get(role).contains(ALICE));

    assertFalse(grantedOnTeamJob(map, role).contains(ALICE));
  }

  /** A bulk change that fails part way still invalidates for the part that happened. */
  @Test
  void failedBulkChangeStillApplies(JenkinsRule j) {
    PermissionEntry bob = new PermissionEntry(AuthorizationType.USER, "bob");
    Role role = new Role("builders", Pattern.compile("team/.*"), Set.of(Permission.READ), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of(ALICE, bob))));
    assertTrue(grantedOnTeamJob(map, role).containsAll(Set.of(ALICE, bob)));

    boolean[] removedOne = {false};
    assertThrows(IllegalStateException.class, () -> map.getGrantedRolesEntries().get(role).removeIf(sid -> {
      if (removedOne[0]) {
        throw new IllegalStateException();
      }
      removedOne[0] = true;
      return true;
    }));
    assertEquals(map.getGrantedRolesEntries().get(role), grantedOnTeamJob(map, role));
    assertEquals(1, grantedOnTeamJob(map, role).size());
  }

  /** A role added under the name of an existing one replaces it, with its sids, so the new definition applies. */
  @Test
  void addingASameNameRoleReplacesIt(JenkinsRule j) {
    PermissionEntry bob = new PermissionEntry(AuthorizationType.USER, "bob");
    Role admins = new Role("team", Pattern.compile("team/.*"), Set.of(Jenkins.ADMINISTER), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(admins, Set.of(ALICE))));
    assertTrue(map.hasPermission(ALICE, Jenkins.ADMINISTER, RoleType.Project, null));

    Role readers = new Role("team", Pattern.compile("team/.*"), Set.of(Item.READ), null, null);
    map.addRole(readers, Set.of(bob));
    assertSame(readers, map.getRole("team"));
    assertFalse(map.hasPermission(bob, Jenkins.ADMINISTER, RoleType.Project, null));
    assertTrue(map.hasPermission(bob, Item.READ, RoleType.Project, null));
    assertFalse(map.hasPermission(ALICE, Item.READ, RoleType.Project, null));
    assertEquals(Set.of(bob), grantedOnTeamJob(map, readers));

    // An equal definition in another instance works the same.
    Role readersAgain = new Role("team", Pattern.compile("team/.*"), Set.of(Item.READ), null, null);
    map.addRole(readersAgain, Set.of(bob));
    assertTrue(map.hasPermission(bob, Item.READ, RoleType.Project, null));
    assertEquals(Set.of(bob), grantedOnTeamJob(map, readersAgain));

    // Adding without sids keeps an existing role.
    map.addRole(new Role("team", Pattern.compile(".*"), Set.of(Jenkins.ADMINISTER), null, null));
    assertSame(readersAgain, map.getRole("team"));
    assertFalse(map.hasPermission(bob, Jenkins.ADMINISTER, RoleType.Project, null));
  }

  /**
   * With user authorities treated as roles, a role removed while a check walks the roles grants nothing through an
   * authority of its name. The realm removes it when the walk first loads the user's authorities.
   */
  @Test
  void roleRemovedDuringTheWalkDoesNotGrantThroughAuthorities(JenkinsRule j) {
    boolean treatAuthoritiesAsRoles = Settings.TREAT_USER_AUTHORITIES_AS_ROLES;
    try {
      Settings.TREAT_USER_AUTHORITIES_AS_ROLES = true;
      Role first = new Role("first", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
      Role removed = new Role("removed", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
      RoleMap map = new RoleMap(new TreeMap<>(Map.of(first, Set.of(), removed, Set.of())));
      j.jenkins.setSecurityRealm(new AuthoritiesRealm("removed", () -> map.removeRole(removed)));

      assertFalse(map.hasPermission(ALICE, Item.BUILD, RoleType.Project, null));
      assertFalse(map.hasPermission(ALICE, Item.BUILD, RoleType.Project, null));
    } finally {
      Settings.TREAT_USER_AUTHORITIES_AS_ROLES = treatAuthoritiesAsRoles;
    }
  }

  /** Assigning and clearing sids while the role is being replaced must not find it missing part way. */
  @Test
  void sidChangesDuringReplacementDoNotFail(JenkinsRule j) throws Exception {
    Role role = new Role("builders", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of())));
    AtomicBoolean done = new AtomicBoolean();
    Thread replacing = new Thread(() -> {
      while (!done.get()) {
        map.addRole(new Role("builders", Pattern.compile(".*"), Set.of(Item.BUILD), null, null), Set.of());
      }
    });
    replacing.start();
    try {
      for (int i = 0; i < 20_000; i++) {
        map.assignRole(role, ALICE);
        map.clearSidsForRole(role);
      }
    } finally {
      done.set(true);
      replacing.join();
    }
  }

  /**
   * A change made directly to a sid set and one made through {@link RoleMap#assignRole} take their locks in the same
   * order. The {@code removeIf} predicate here assigns another role while another thread is assigning to the set.
   */
  @Test
  void directAndRoleMapChangesDoNotDeadlock(JenkinsRule j) throws Exception {
    PermissionEntry bob = new PermissionEntry(AuthorizationType.USER, "bob");
    Role role = new Role("builders", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
    Role other = new Role("other", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
    RoleMap map = new RoleMap();
    map.addRole(role, Set.of(ALICE));
    map.addRole(other, Set.of());
    Thread[] assigning = new Thread[1];
    Thread removing = new Thread(() -> map.getGrantedRolesEntries().get(role).removeIf(sid -> {
      assigning[0] = new Thread(() -> map.assignRole(role, bob));
      assigning[0].setDaemon(true);
      assigning[0].start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (assigning[0].getState() != Thread.State.BLOCKED && assigning[0].isAlive() && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      map.assignRole(other, new PermissionEntry(AuthorizationType.USER, "carol"));
      return false;
    }));
    removing.setDaemon(true);
    removing.start();
    removing.join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(removing.isAlive(), "removeIf finished");
    assigning[0].join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(assigning[0].isAlive(), "assignRole finished");
    assertTrue(map.getGrantedRolesEntries().get(role).contains(bob));
  }

  /** Checks iterate the sid sets while they can change, which must not throw. */
  @Test
  void sidSetsCanChangeWhileIterated(JenkinsRule j) {
    PermissionEntry bob = new PermissionEntry(AuthorizationType.USER, "bob");
    PermissionEntry carol = new PermissionEntry(AuthorizationType.USER, "carol");
    Role role = new Role("builders", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
    RoleMap map = new RoleMap(new TreeMap<>(Map.of(role, Set.of(ALICE, bob))));
    for (RoleMap m : new RoleMap[] {map, map.newMatchingRoleMap("job")}) {
      Set<PermissionEntry> sids = m.getGrantedRolesEntries().get(role);
      Iterator<PermissionEntry> iterator = sids.iterator();
      iterator.next();
      sids.add(carol);
      sids.remove(carol);
      assertDoesNotThrow(iterator::next);
    }
  }

  /** Gives every user one authority, and runs {@code onFirstLoad} the first time it loads a user. */
  private static final class AuthoritiesRealm extends AbstractPasswordBasedSecurityRealm {
    private final String authority;
    private Runnable onFirstLoad;

    AuthoritiesRealm(String authority, Runnable onFirstLoad) {
      this.authority = authority;
      this.onFirstLoad = onFirstLoad;
    }

    @Override
    protected UserDetails authenticate2(String username, String password) {
      throw new UnsupportedOperationException();
    }

    @Override
    public UserDetails loadUserByUsername2(String username) {
      if (onFirstLoad != null) {
        Runnable run = onFirstLoad;
        onFirstLoad = null;
        run.run();
      }
      return new org.springframework.security.core.userdetails.User(username, "", List.of(
          new SimpleGrantedAuthority(authority)));
    }

    @Override
    public GroupDetails loadGroupByGroupname2(String groupname, boolean fetchMembers) {
      throw new UnsupportedOperationException();
    }
  }

  private static Set<PermissionEntry> grantedOnTeamJob(RoleMap map, Role role) {
    return map.newMatchingRoleMap("team/job").getGrantedRolesEntries().get(role);
  }

  /**
   * The kept item ACL holds the item, so it must not keep a deleted item in memory, but it is not lost while it is in
   * use.
   */
  @Test
  void itemAclDoesNotKeepADeletedItem(JenkinsRule j) throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    Role builders = new Role("builders", Pattern.compile("job"), Set.of(Item.BUILD), null, null);
    RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(Map.of(RoleBasedAuthorizationStrategy.PROJECT,
        new RoleMap(new TreeMap<>(Map.of(builders, Set.of(ALICE))))));
    j.jenkins.setAuthorizationStrategy(strategy);
    FreeStyleProject job = j.createFreeStyleProject("job");
    assertTrue(strategy.getACL(job).hasPermission2(User.getById("alice", true).impersonate2(), Item.BUILD));

    // While the ACL is in use, collecting garbage does not lose it.
    ACL acl = strategy.getACL(job);
    WeakReference<Object> garbage = new WeakReference<>(new Object());
    MemoryAssert.assertGC(garbage, false);
    assertSame(acl, strategy.getACL(job));
    acl = null;

    WeakReference<FreeStyleProject> deleted = new WeakReference<>(job);
    job.delete();
    job = null;
    MemoryAssert.assertGC(deleted, false);
  }

  @Test
  void itemAclIsReusedAndFollowsRoleChanges(JenkinsRule j) throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    Role builders = new Role("builders", Pattern.compile("job"), Set.of(Item.BUILD), null, null);
    RoleMap items = new RoleMap(new TreeMap<>(Map.of(builders, new HashSet<>())));
    RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(
        Map.of(RoleBasedAuthorizationStrategy.PROJECT, items));
    j.jenkins.setAuthorizationStrategy(strategy);
    FreeStyleProject job = j.createFreeStyleProject("job");
    Authentication alice = User.getById("alice", true).impersonate2();

    ACL acl = strategy.getACL(job);
    assertSame(acl, strategy.getACL(job));
    assertSame(strategy.getRootACL(), strategy.getRootACL());
    assertFalse(acl.hasPermission2(alice, Item.BUILD));

    items.assignRole(builders, ALICE);
    assertTrue(strategy.getACL(job).hasPermission2(alice, Item.BUILD));
  }
}
