package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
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

  private static Set<PermissionEntry> grantedOnTeamJob(RoleMap map, Role role) {
    return map.newMatchingRoleMap("team/job").getGrantedRolesEntries().get(role);
  }
}
