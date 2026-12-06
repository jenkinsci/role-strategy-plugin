package com.michelin.cio.hudson.plugins.rolestrategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.synopsys.arc.jenkins.plugins.rolestrategy.Macro;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleMacroExtension;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.AbstractPasswordBasedSecurityRealm;
import hudson.security.AccessControlled;
import hudson.security.GroupDetails;
import hudson.security.Permission;
import hudson.security.SidACL;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import jenkins.model.IdStrategy;
import org.jenkinsci.plugins.rolestrategy.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * {@link RoleMap#getItemAcl} looks up the roles assigned to a sid and tests only those against the item. It must
 * answer exactly as the ACL of the map of roles covering the item did.
 */
@WithJenkins
class RoleMapItemAclTest {

  private static final String[] SIDS = {"alice", "Alice", "bob", "BOB", "devs", "Devs", "ops", "authenticated", "x@Example.com"};

  private static final String[] NAMES = {
    "team1", "team1/job", "team1/sub/job", "team10", "team10/job", "Team1/job", "team2/job", "other", "team1x", "sub",
  };

  private static final Permission[] PERMISSIONS = {Item.READ, Item.BUILD, Item.CONFIGURE, Item.DISCOVER};

  private JenkinsRule j;
  private boolean forceCaseSensitive;

  @BeforeEach
  void setUp(JenkinsRule j) {
    this.j = j;
    forceCaseSensitive = RoleMap.FORCE_CASE_SENSITIVE;
  }

  @AfterEach
  void restore() {
    RoleMap.FORCE_CASE_SENSITIVE = forceCaseSensitive;
  }

  @Test
  void caseInsensitiveRealm() {
    compareWithMatchingRoleMaps(new IdStrategy.CaseInsensitive(), new IdStrategy.CaseInsensitive(), false, 1);
  }

  @Test
  void caseSensitiveRealm() {
    compareWithMatchingRoleMaps(new IdStrategy.CaseSensitive(), new IdStrategy.CaseSensitive(), false, 2);
  }

  @Test
  void emailAddressUsersWithCaseInsensitiveGroups() {
    compareWithMatchingRoleMaps(new IdStrategy.CaseSensitiveEmailAddress(), new IdStrategy.CaseInsensitive(), false, 3);
  }

  @Test
  void forcedCaseSensitivity() {
    compareWithMatchingRoleMaps(new IdStrategy.CaseInsensitive(), new IdStrategy.CaseInsensitive(), true, 4);
  }

  /** Strategies outside core are not indexed, so checks go through the map of roles covering the item. */
  @Test
  void customStrategy() {
    compareWithMatchingRoleMaps(new LengthIdStrategy(), new LengthIdStrategy(), false, 5);
  }

  /**
   * Macro roles decide through their extension with the real item: {@code @BuildableJob} grants on a job only while it
   * is buildable, and only for jobs its pattern covers. A reused ACL must follow the job's state.
   */
  @Test
  void macroRolesDecideWithTheItem() throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    Role buildable = new Role("@BuildableJob", Pattern.compile("team1/.*"), Set.of(Item.BUILD), null, null);
    RoleMap items = new RoleMap(new TreeMap<>(Map.of(buildable, Set.of(new PermissionEntry(AuthorizationType.USER, "alice")))));
    RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(
        Map.of(RoleBasedAuthorizationStrategy.PROJECT, items));
    j.jenkins.setAuthorizationStrategy(strategy);
    FreeStyleProject inScope = j.createFolder("team1").createProject(FreeStyleProject.class, "job");
    FreeStyleProject outOfScope = j.createFolder("team2").createProject(FreeStyleProject.class, "job");
    Authentication alice = User.getById("alice", true).impersonate2();
    Authentication bob = User.getById("bob", true).impersonate2();

    ACL acl = strategy.getACL(inScope);
    assertBuild(true, acl, items, inScope, alice);
    assertBuild(false, acl, items, inScope, bob);
    assertBuild(false, strategy.getACL(outOfScope), items, outOfScope, alice);

    inScope.disable();
    assertSame(acl, strategy.getACL(inScope));
    assertBuild(false, acl, items, inScope, alice);

    inScope.enable();
    assertBuild(true, acl, items, inScope, alice);
  }

  /**
   * Treating user authorities as roles can be turned on at any time, including while a check on an item is running. The
   * realm turns it on when the check asks for the id strategy, after the check decided not to treat authorities as
   * roles. The roles walked for the authorities must still be the item's.
   */
  @Test
  void authoritiesTurnedOnDuringACheckKeepToTheItemsRoles() throws Exception {
    boolean treatAuthoritiesAsRoles = Settings.TREAT_USER_AUTHORITIES_AS_ROLES;
    try {
      Settings.TREAT_USER_AUTHORITIES_AS_ROLES = false;
      j.jenkins.setSecurityRealm(new Realm(new IdStrategy.CaseInsensitive(), new IdStrategy.CaseInsensitive()) {
        @Override
        public IdStrategy getUserIdStrategy() {
          boolean fromCheck = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
              .skip(1).findFirst().filter(f -> f.getDeclaringClass() == RoleMap.class && f.getMethodName().equals("hasPermission"))
              .isPresent());
          if (fromCheck) {
            Settings.TREAT_USER_AUTHORITIES_AS_ROLES = true;
          }
          return super.getUserIdStrategy();
        }
      });
      Role team2 = new Role("team2", Pattern.compile("team2/.*"), Set.of(Item.BUILD), null, null);
      RoleMap items = new RoleMap(new TreeMap<>(Map.of(team2, Set.of(new PermissionEntry(AuthorizationType.USER, "bob")))));
      RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(
          Map.of(RoleBasedAuthorizationStrategy.PROJECT, items));
      j.jenkins.setAuthorizationStrategy(strategy);
      FreeStyleProject job = j.createFolder("team1").createProject(FreeStyleProject.class, "job");
      Authentication bob = new UsernamePasswordAuthenticationToken("bob", "", List.of());

      assertFalse(strategy.getACL(job).hasPermission2(bob, Item.BUILD));
      assertTrue(Settings.TREAT_USER_AUTHORITIES_AS_ROLES, "the setting was turned on during the check");
    } finally {
      Settings.TREAT_USER_AUTHORITIES_AS_ROLES = treatAuthoritiesAsRoles;
    }
  }

  /** A role narrowed through {@link RoleMap#addRole(Role, Set)} under the same name grants only in its new scope. */
  @Test
  void sameNameReplacementGrantsOnlyInItsScope() throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    Role wide = new Role("team", Pattern.compile("team1/.*|team2/.*"), Set.of(Item.BUILD), null, null);
    RoleMap items = new RoleMap(new TreeMap<>(Map.of(wide, Set.of(new PermissionEntry(AuthorizationType.USER, "alice")))));
    RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(
        Map.of(RoleBasedAuthorizationStrategy.PROJECT, items));
    j.jenkins.setAuthorizationStrategy(strategy);
    FreeStyleProject team1 = j.createFolder("team1").createProject(FreeStyleProject.class, "job");
    FreeStyleProject team2 = j.createFolder("team2").createProject(FreeStyleProject.class, "job");
    Authentication alice = User.getById("alice", true).impersonate2();
    Authentication bob = User.getById("bob", true).impersonate2();
    assertBuild(true, strategy.getACL(team2), items, team2, alice);

    items.addRole(new Role("team", Pattern.compile("team1/.*"), Set.of(Item.BUILD), null, null),
        Set.of(new PermissionEntry(AuthorizationType.USER, "bob")));
    assertBuild(true, strategy.getACL(team1), items, team1, bob);
    assertBuild(false, strategy.getACL(team2), items, team2, bob);
    assertBuild(false, strategy.getACL(team2), items, team2, alice);
  }

  /**
   * A role removed while a check walks the roles is skipped, not paired with the sids of a same-name role that
   * replaced it. The "@Replace" macro role makes the replacement from inside the walk.
   */
  @Test
  void roleReplacedDuringTheWalkDoesNotGrant() throws Exception {
    j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
    PermissionEntry alice = new PermissionEntry(AuthorizationType.USER, "alice");
    Role replace = new Role("@Replace", Pattern.compile(".*"), Set.of(Item.BUILD), null, null);
    Role wide = new Role("@Yes", Pattern.compile("job"), Set.of(Item.BUILD), null, null);
    Role narrowed = new Role("@Yes", Pattern.compile("other"), Set.of(Item.BUILD), null, null);
    RoleMap items = new RoleMap(new TreeMap<>(Map.of(replace, Set.of(alice), wide, Set.of())));
    RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(
        Map.of(RoleBasedAuthorizationStrategy.PROJECT, items));
    j.jenkins.setAuthorizationStrategy(strategy);
    FreeStyleProject job = j.createFreeStyleProject("job");
    Authentication user = User.getById("alice", true).impersonate2();

    ReplaceMacro.action.set(() -> {
      items.removeRole(wide);
      items.addRole(narrowed, Set.of(alice));
    });
    clearMacroExtensionCache();
    try {
      assertFalse(strategy.getACL(job).hasPermission2(user, Item.BUILD));
      assertNull(ReplaceMacro.action.get(), "the walk reached @Replace");
      assertFalse(strategy.getACL(job).hasPermission2(user, Item.BUILD));
    } finally {
      clearMacroExtensionCache();
    }
  }

  /** Macro extensions are looked up once per JVM, so the extensions of this test need a fresh lookup. */
  private static void clearMacroExtensionCache() throws ReflectiveOperationException {
    Field cache = RoleMacroExtension.class.getDeclaredField("NAME_CACHE");
    cache.setAccessible(true);
    ((Map<?, ?>) cache.get(null)).clear();
  }

  /** Runs {@link #action} once, then denies. */
  @TestExtension("roleReplacedDuringTheWalkDoesNotGrant")
  public static class ReplaceMacro extends RoleMacroExtension {
    static final AtomicReference<Runnable> action = new AtomicReference<>();

    @Override
    public String getName() {
      return "Replace";
    }

    @Override
    public boolean IsApplicable(RoleType roleType) {
      return true;
    }

    @Override
    public boolean hasPermission(PermissionEntry sid, Permission p, RoleType type, AccessControlled item, Macro macro) {
      Runnable run = action.getAndSet(null);
      if (run != null) {
        run.run();
      }
      return false;
    }

    @Override
    public String getDescription() {
      return "Replaces a role";
    }
  }

  /** Always grants. */
  @TestExtension("roleReplacedDuringTheWalkDoesNotGrant")
  public static class YesMacro extends RoleMacroExtension {
    @Override
    public String getName() {
      return "Yes";
    }

    @Override
    public boolean IsApplicable(RoleType roleType) {
      return true;
    }

    @Override
    public boolean hasPermission(PermissionEntry sid, Permission p, RoleType type, AccessControlled item, Macro macro) {
      return true;
    }

    @Override
    public String getDescription() {
      return "Grants";
    }
  }

  private static void assertBuild(boolean expected, ACL acl, RoleMap items, Item item, Authentication user) {
    ACL matching = items.newMatchingRoleMap(item.getFullName()).getACL(RoleType.Project, item);
    assertEquals(expected, matching.hasPermission2(user, Item.BUILD), "matching role map for " + item.getFullName());
    assertEquals(expected, acl.hasPermission2(user, Item.BUILD), "item ACL for " + item.getFullName());
  }

  private void compareWithMatchingRoleMaps(IdStrategy users, IdStrategy groups, boolean caseSensitive, long seed) {
    j.jenkins.setSecurityRealm(new Realm(users, groups));
    RoleMap.FORCE_CASE_SENSITIVE = caseSensitive;
    Random random = new Random(seed);
    AuthorizationType[] types = AuthorizationType.values();
    SidACL root = new RoleMap().getACL(RoleType.Global, null);
    int granted = 0;
    for (int round = 0; round < 100; round++) {
      SortedMap<Role, Set<PermissionEntry>> roles = new TreeMap<>();
      List<Role> created = new ArrayList<>();
      for (int r = 0, count = 1 + random.nextInt(12); r < count; r++) {
        Set<Permission> permissions = new HashSet<>();
        for (int p = 0, n = 1 + random.nextInt(2); p < n; p++) {
          permissions.add(PERMISSIONS[random.nextInt(PERMISSIONS.length)]);
        }
        Role role = randomRole(random, r, permissions);
        Set<PermissionEntry> entries = new HashSet<>();
        for (int e = 0, n = random.nextInt(4); e < n; e++) {
          entries.add(new PermissionEntry(types[random.nextInt(types.length)], SIDS[random.nextInt(SIDS.length)]));
        }
        roles.put(role, entries);
        created.add(role);
      }
      RoleMap map = new RoleMap(roles);
      for (int step = 0; step < 3; step++) {
        for (int q = 0; q < 40; q++) {
          String name = NAMES[random.nextInt(NAMES.length)];
          Authentication user = user(random);
          Permission permission = PERMISSIONS[random.nextInt(PERMISSIONS.length)];
          ACL expected = map.newMatchingRoleMap(name).getACL(RoleType.Project, null).newInheritingACL(root);
          ACL actual = map.getItemAcl(RoleType.Project, null, name, root);
          boolean answer = expected.hasPermission2(user, permission);
          granted += answer ? 1 : 0;
          assertEquals(answer, actual.hasPermission2(user, permission),
              () -> user.getName() + " " + user.getAuthorities() + " " + permission.getId() + " on " + name + " in "
                  + map.getGrantedRolesEntries());
        }
        // Answers must follow changes to the sids assigned.
        Role role = created.get(random.nextInt(created.size()));
        PermissionEntry entry = new PermissionEntry(types[random.nextInt(types.length)], SIDS[random.nextInt(SIDS.length)]);
        if (random.nextBoolean()) {
          map.assignRole(role, entry);
        } else {
          map.deleteSids(entry);
        }
      }
    }
    // Most checks are denied; enough must be granted for the comparison to mean something.
    int total = granted;
    assertTrue(granted > 1000, () -> "only " + total + " of 12000 checks granted");
  }

  private static Role randomRole(Random random, int index, Set<Permission> permissions) {
    String name = random.nextInt(8) == 0 ? "@Stub" + index : "role" + index;
    return switch (random.nextInt(4)) {
      case 0 -> new Role(name, Pattern.compile("team1"), permissions, null, null);
      case 1 -> new Role(name, Pattern.compile("(team1/sub|team10|other)(/.*)?"), permissions, null, null);
      case 2 -> new Role(name, Pattern.compile("team1(/.*)?"), permissions, null, null);
      default -> new Role(name, Pattern.compile(random.nextBoolean() ? ".*" : "(?i)team[0-9]+/.*"), permissions, null, null);
    };
  }

  private static Authentication user(Random random) {
    List<GrantedAuthority> authorities = new ArrayList<>();
    for (int g = 0, n = random.nextInt(3); g < n; g++) {
      authorities.add(new SimpleGrantedAuthority(SIDS[random.nextInt(SIDS.length)]));
    }
    return new UsernamePasswordAuthenticationToken(SIDS[random.nextInt(SIDS.length)], "", authorities);
  }

  /** Treats ids of the same length as equal while keeping them as distinct keys. */
  private static final class LengthIdStrategy extends IdStrategy {
    @Override
    public int compare(String id1, String id2) {
      return Integer.compare(id1.length(), id2.length());
    }
  }

  private static class Realm extends AbstractPasswordBasedSecurityRealm {
    private final IdStrategy users;
    private final IdStrategy groups;

    Realm(IdStrategy users, IdStrategy groups) {
      this.users = users;
      this.groups = groups;
    }

    @Override
    public IdStrategy getUserIdStrategy() {
      return users;
    }

    @Override
    public IdStrategy getGroupIdStrategy() {
      return groups;
    }

    @Override
    protected UserDetails authenticate2(String username, String password) {
      throw new UnsupportedOperationException();
    }

    @Override
    public UserDetails loadUserByUsername2(String username) {
      throw new UnsupportedOperationException();
    }

    @Override
    public GroupDetails loadGroupByGroupname2(String groupname, boolean fetchMembers) {
      throw new UnsupportedOperationException();
    }
  }
}
