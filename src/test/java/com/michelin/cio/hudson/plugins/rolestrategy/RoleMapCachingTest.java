package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Item;
import hudson.security.Permission;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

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

  private static Set<PermissionEntry> grantedOnTeamJob(RoleMap map, Role role) {
    return map.newMatchingRoleMap("team/job").getGrantedRolesEntries().get(role);
  }
}
