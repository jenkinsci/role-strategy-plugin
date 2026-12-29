/*
 * The MIT License
 *
 * Copyright (c) 2010, Manufacture Française des Pneumatiques Michelin, Thomas Maurel
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package com.michelin.cio.hudson.plugins.rolestrategy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.synopsys.arc.jenkins.plugins.rolestrategy.IMacroExtension;
import com.synopsys.arc.jenkins.plugins.rolestrategy.Macro;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleMacroExtension;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Util;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Node;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.AccessControlled;
import hudson.security.AuthorizationStrategy;
import hudson.security.Permission;
import hudson.security.SecurityRealm;
import hudson.security.SidACL;
import java.lang.ref.WeakReference;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jenkins.model.IdStrategy;
import jenkins.model.Jenkins;
import jenkins.model.ProjectNamingStrategy;
import org.acegisecurity.acls.sid.PrincipalSid;
import org.acegisecurity.acls.sid.Sid;
import org.jenkinsci.plugins.rolestrategy.RoleBasedProjectNamingStrategy;
import org.jenkinsci.plugins.rolestrategy.Settings;
import org.jenkinsci.plugins.rolestrategy.permissions.PermissionHelper;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

/**
 * Class holding a map for each kind of {@link AccessControlled} object, associating each {@link Role} with the
 * concerned {@link User}s/groups.
 *
 * @author Thomas Maurel
 */
public class RoleMap {

  @SuppressFBWarnings("MS_SHOULD_BE_FINAL") // Used to allow old behaviour
  @Restricted(NoExternalUse.class)
  public static boolean FORCE_CASE_SENSITIVE = Boolean.getBoolean(RoleMap.class.getName() + ".FORCE_CASE_SENSITIVE");

  /**
   * Map associating each {@link Role} with the concerned {@link User}s/groups.
   */
  private final ConcurrentNavigableMap<Role, Set<PermissionEntry>> grantedRoles;

  private static final Logger LOGGER = Logger.getLogger(RoleMap.class.getName());

  /** See {@link #implyingChain}. Permissions are a fixed, small set, so entries are never evicted. */
  private static final Map<Permission, Permission[]> IMPLYING_CHAINS = new ConcurrentHashMap<>();

  /**
   * User details for {@link Settings#TREAT_USER_AUTHORITIES_AS_ROLES}. Created when first needed, like
   * {@link #matchingRoleMapCache}, because every {@link #newMatchingRoleMap} miss creates a map and building a cache
   * costs more than the rest of that.
   */
  @CheckForNull
  private volatile Cache<String, UserDetails> userDetailsCache;

  /** Guards the creation of {@link #userDetailsCache} and {@link #matchingRoleMapCache}. */
  private final transient Object cacheLock = new Object();

  /**
   * Held while adding or removing roles, and while the methods of this class change assigned sids. Roles compare by name
   * only, and a map keeps the key it already has when a same-name key is put, so a role is replaced by removing the old
   * one first. The lock keeps a concurrent addition from landing in between, which would leave a key whose
   * {@link SidSet} belongs to another role, and keeps sid changes from finding the role missing or changing the set of
   * the role being replaced.
   */
  private final transient Object roleLock = new Object();

  /**
   * {@link RoleMap}s are created again and again using {@link RoleMap#newMatchingRoleMap(String)} for different
   * permissions for the same {@code itemNamePrefix}, so cache them and avoid matching every role again.
   *
   * <p>Entries have no time based expiry because that reads the clock on every lookup, which is expensive on hosts
   * without a fast clock source. They are cleared whenever roles or sids change, including changes made directly to the
   * sid sets returned by {@link #getGrantedRolesEntries()}, and an entry built before the latest change is never used,
   * see {@link #grantVersion}.
   *
   * <p>Maintenance such as eviction runs on the calling thread. With Caffeine's default executor every miss once the
   * cache is full hands it to the common pool, and waking a pool thread costs more than the eviction itself.
   */
  @CheckForNull
  private volatile Cache<String, RoleMap> matchingRoleMapCache;

  /**
   * Counts changes to roles and their assigned sids, so {@link #sidIndex} is rebuilt after any of them. Clearing
   * {@link #matchingRoleMapCache} does not discard a map that is still being built, so each map records the count it
   * was built from and is rebuilt if a change came after.
   */
  private final AtomicLong grantVersion = new AtomicLong();

  /** For a map in {@link #matchingRoleMapCache}, the {@link #grantVersion} of the map it was built from. */
  private transient long builtFromVersion;

  /**
   * Counts additions and removals of roles, so {@link #matchIndex} is rebuilt after the set of roles changes. Changes
   * to assigned sids do not affect which roles match an item and do not count.
   */
  private final AtomicLong roleSetVersion = new AtomicLong();

  /**
   * Folder-scoped roles indexed by folder, so a {@link #matchingRoleMapCache} miss looks up the item's parent folders
   * instead of testing every folder role. {@code null} until first needed.
   */
  @CheckForNull
  private volatile MatchIndex matchIndex;

  /**
   * {@link ItemScope}s by item name, for {@link #getItemAcl}. They hold no sids or permissions, so changes to roles
   * never make them stale; the bound only limits memory. Created when first needed.
   */
  @CheckForNull
  private volatile Cache<String, ItemScope> itemScopeCache;

  /**
   * Roles by assigned sid, so a permission check looks up the sid instead of comparing it with the sids of every role.
   * {@code null} until first needed.
   */
  @CheckForNull
  private volatile SidIndex sidIndex;

  RoleMap() {
    this.grantedRoles = new ConcurrentSkipListMap<>();
  }

  /**
   * Constructor.
   *
   * @param grantedRoles Roles to be granted.
   */
  @DataBoundConstructor
  public RoleMap(@NonNull SortedMap<Role, Set<PermissionEntry>> grantedRoles) {
    this();
    for (Map.Entry<Role, Set<PermissionEntry>> entry : grantedRoles.entrySet()) {
      // Checks iterate the sets while they can change, so they must not throw ConcurrentModificationException.
      Set<PermissionEntry> sids = ConcurrentHashMap.newKeySet();
      sids.addAll(entry.getValue());
      this.grantedRoles.put(entry.getKey(), new SidSet(entry.getKey(), sids));
    }
  }

  /**
   * Check if the given sid has the provided {@link Permission}.
   *
   * @return True if the sid's granted permission
   */
  @Restricted(NoExternalUse.class)
  public boolean hasPermission(PermissionEntry sid, Permission permission, RoleType roleType, AccessControlled controlledItem) {
    return hasPermission(sid.getType(), sid.getSid(), permission, roleType, controlledItem);
  }

  /**
   * {@link #hasPermission(PermissionEntry, Permission, RoleType, AccessControlled)} for a sid given by its parts, so
   * {@link AclImpl} can ask for each of a user's identities without creating an entry for each when none is needed.
   */
  private boolean hasPermission(AuthorizationType type, String sidName, Permission permission, RoleType roleType,
      AccessControlled controlledItem) {
    SecurityRealm securityRealm = Jenkins.get().getSecurityRealm();
    return hasPermission(type, sidName, permission, roleType, controlledItem, securityRealm, sidIndex(securityRealm),
        null);
  }

  /**
   * See {@link #hasPermission(PermissionEntry, Permission, RoleType, AccessControlled)}.
   *
   * @param index the {@link #sidIndex}, or {@code null} to compare sids role by role
   * @param scope when given, only roles covering its item count; requires {@code index}
   */
  private boolean hasPermission(AuthorizationType type, String sidName, Permission permission, RoleType roleType,
      AccessControlled controlledItem, SecurityRealm securityRealm, @CheckForNull SidIndex index,
      @CheckForNull ItemScope scope) {
    final Permission[] implying = implyingChain(permission);
    final boolean principal = type == AuthorizationType.USER;
    final IdStrategy strategy = principal ? securityRealm.getUserIdStrategy() : securityRealm.getGroupIdStrategy();

    final Collection<Role> rolesToWalk;
    if (index == null) {
      rolesToWalk = getRoles();
    } else if (index.grants(type, sidName, principal, implying, strategy, scope)) {
      if (index.version() == grantVersion.get()) {
        return true;
      }
      // Roles or sids changed during the check, so the assignment found may be gone while the role's permissions are
      // read as they are now: decide from the current roles instead, still only those covering the item.
      rolesToWalk = scope == null ? getRoles() : scope.covered(new ArrayList<>(getRoles()));
    } else if (Settings.TREAT_USER_AUTHORITIES_AS_ROLES && principal) {
      // Any role can match by name through the user's authorities, which the index does not cover. A scoped check
      // only gets here if the setting was turned on since its caller looked, and must still keep to the item's roles.
      rolesToWalk = scope == null ? getRoles() : scope.covered(new ArrayList<>(getRoles()));
    } else {
      // Macro roles decide through their extension, so the index leaves them out.
      rolesToWalk = scope == null ? index.macroRoles() : scope.covered(index.macroRoles());
    }
    if (rolesToWalk.isEmpty()) {
      return false;
    }

    final PermissionEntry sid = new PermissionEntry(type, sidName);
    final boolean[] hasPermission = { false };

    // Walk through the roles, and only add the roles having the given permission,
    // or a permission implying the given permission
    new RoleWalker(rolesToWalk) {

      /**
       * Checks whether the given sid is granted permission.
       * First checks if there is a dedicated match for user/group.
       * If not checks if there is an entry for either.
       *
       * @param entries The sids assigned to the current role
       * @param entry The permission entry to check
       * @return The PermissionEntry that matched or null if nothing matched.
       */
      @CheckForNull
      private PermissionEntry hasPermission(Set<PermissionEntry> entries, PermissionEntry entry) {
        if (entries.contains(entry)) {
          return entry;
        }
        PermissionEntry eitherEntry = new PermissionEntry(AuthorizationType.EITHER, entry.getSid());
        if (entries.contains(eitherEntry)) {
          return eitherEntry;
        }
        if (!FORCE_CASE_SENSITIVE) {
          for (PermissionEntry pe : entries) {
            if (pe.isApplicable(principal) && strategy.equals(pe.getSid(), entry.getSid())) {
              return pe;
            }
          }
        }
        return null;
      }

      @Override
      public void perform(Role current) {
        if (hasAnyEnabled(current, implying)) {
          Set<PermissionEntry> entries = sidsOf(current);
          if (entries == null) {
            // Removed or replaced since the walk started, so it grants nothing, through its sids or the authorities.
            return;
          }
          PermissionEntry entry = hasPermission(entries, sid);
          if (entry != null) {
            // Handle roles macro
            if (Macro.isMacro(current)) {
              Macro macro = RoleMacroExtension.getMacro(current.getName());
              if (controlledItem != null && macro != null) {
                RoleMacroExtension macroExtension = RoleMacroExtension.getMacroExtension(macro.getName());
                if (macroExtension.IsApplicable(roleType)) {
                  if (Util.isOverridden(IMacroExtension.class, macroExtension.getClass(), "hasPermission", PermissionEntry.class,
                      Permission.class, RoleType.class, AccessControlled.class, Macro.class)) {
                    if (macroExtension.hasPermission(entry, permission, roleType, controlledItem, macro)) {
                      hasPermission[0] = true;
                      abort();
                    }
                  } else {
                    if (macroExtension.hasPermission(entry.getSid(), permission, roleType, controlledItem, macro)) {
                      hasPermission[0] = true;
                      abort();
                    }
                  }
                }
              }
            } else {
              hasPermission[0] = true;
              abort();
            }
          } else if (Settings.TREAT_USER_AUTHORITIES_AS_ROLES && sid.getType() == AuthorizationType.USER) {
            try {
              Cache<String, UserDetails> cache = userDetailsCache();
              UserDetails userDetails = cache.getIfPresent(sid.getSid());
              if (userDetails == null) {
                userDetails = Jenkins.get().getSecurityRealm().loadUserByUsername2(sid.getSid());
                cache.put(sid.getSid(), userDetails);
              }
              for (GrantedAuthority grantedAuthority : userDetails.getAuthorities()) {
                if (current.getName().equals(grantedAuthority.getAuthority())) {
                  hasPermission[0] = true;
                  abort();
                  return;
                }
              }
            } catch (RuntimeException ex) {
              // There maybe issues in the logic, which lead to IllegalStateException in Acegi
              // Security (JENKINS-35652)
              // So we want to ensure this method does not fail horribly in such case
              LOGGER.log(Level.WARNING, "Unhandled exception during user authorities processing", ex);
            }
          }
        }
      }
    };
    return hasPermission[0];
  }

  /** {@link #hasPermission(AuthorizationType, String, Permission, RoleType, AccessControlled)} for one item. */
  private boolean hasPermissionInScope(ItemScope scope, AuthorizationType type, String sidName, Permission permission,
      RoleType roleType, AccessControlled controlledItem) {
    SecurityRealm securityRealm = Jenkins.get().getSecurityRealm();
    SidIndex index = sidIndex(securityRealm);
    if (index == null || Settings.TREAT_USER_AUTHORITIES_AS_ROLES && type == AuthorizationType.USER) {
      // Both walk every role, so they go through the map of the roles covering the item.
      return newMatchingRoleMap(scope.name).hasPermission(type, sidName, permission, roleType, controlledItem);
    }
    return hasPermission(type, sidName, permission, roleType, controlledItem, securityRealm, index, scope);
  }

  /**
   * The current {@link SidIndex}, rebuilt when roles, sids, the id strategies or {@link #FORCE_CASE_SENSITIVE} changed.
   *
   * @return the index, or {@code null} when an id strategy does not define equality by {@link IdStrategy#keyFor}, in
   *     which case sids are compared role by role
   */
  @CheckForNull
  private SidIndex sidIndex(SecurityRealm securityRealm) {
    IdStrategy userStrategy = securityRealm.getUserIdStrategy();
    IdStrategy groupStrategy = securityRealm.getGroupIdStrategy();
    boolean caseSensitive = FORCE_CASE_SENSITIVE;
    if (!caseSensitive && !(equalityIsKeyFor(userStrategy) && equalityIsKeyFor(groupStrategy))) {
      return null;
    }
    long version = grantVersion.get();
    SidIndex index = sidIndex;
    if (index == null || index.version() != version || index.caseSensitive() != caseSensitive
        || !userStrategy.equals(index.userStrategy()) || !groupStrategy.equals(index.groupStrategy())) {
      index = SidIndex.build(version, caseSensitive, userStrategy, groupStrategy, grantedRoles);
      sidIndex = index;
    }
    return index;
  }

  /**
   * Whether two ids are equal exactly when their {@link IdStrategy#keyFor} values are, so ids can be looked up by key.
   * True for the strategies in Jenkins core; other implementations do not promise it.
   */
  private static boolean equalityIsKeyFor(IdStrategy strategy) {
    Class<?> type = strategy.getClass();
    return type == IdStrategy.CaseInsensitive.class || type == IdStrategy.CaseSensitive.class
        || type == IdStrategy.CaseSensitiveEmailAddress.class;
  }

  /** The most ids each of {@link #KEY_CACHES} holds before it starts over. */
  private static final int KEY_CACHE_SIZE = 10_000;

  /**
   * {@link IdStrategy#keyFor} results by id, for each strategy class {@link #equalityIsKeyFor} accepts. Their keys
   * depend only on the id, and looking one up costs less than lower-casing every identity on every check.
   */
  private static final Map<Class<?>, Map<String, String>> KEY_CACHES = new ConcurrentHashMap<>();

  private static Map<String, String> keyCache(IdStrategy strategy) {
    return KEY_CACHES.computeIfAbsent(strategy.getClass(), type -> new ConcurrentHashMap<>());
  }

  /** A role assigned to a sid, as written in the role's entry. */
  private record Assignment(String sid, Role role) {
  }

  /**
   * Non-macro roles by assigned sid, for {@link #hasPermission}. Roles are referenced rather than copied, so permission
   * changes from templates apply immediately.
   *
   * @param version       {@link #grantVersion} when this index was built
   * @param caseSensitive whether it was built for {@link #FORCE_CASE_SENSITIVE}
   * @param userStrategy  the user id strategy keys in {@code users} come from
   * @param groupStrategy the group id strategy keys in {@code groups} come from
   * @param exact         with {@link #FORCE_CASE_SENSITIVE}: roles by exact entry
   * @param users         otherwise: roles assigned to users (user and either entries), by user id key
   * @param groups        otherwise: roles assigned to groups (group and either entries), by group id key
   * @param macroRoles    roles whose extension decides, which are always walked
   * @param userKeys      the shared {@link #KEY_CACHES} entry for {@code userStrategy}
   * @param groupKeys     the shared {@link #KEY_CACHES} entry for {@code groupStrategy}
   */
  private record SidIndex(long version, boolean caseSensitive, IdStrategy userStrategy, IdStrategy groupStrategy,
      Map<PermissionEntry, List<Role>> exact, Map<String, List<Assignment>> users, Map<String, List<Assignment>> groups,
      List<Role> macroRoles, Map<String, String> userKeys, Map<String, String> groupKeys) {

    static SidIndex build(long version, boolean caseSensitive, IdStrategy userStrategy, IdStrategy groupStrategy,
        Map<Role, Set<PermissionEntry>> grantedRoles) {
      Map<PermissionEntry, List<Role>> exact = new HashMap<>();
      Map<String, List<Assignment>> users = new HashMap<>();
      Map<String, List<Assignment>> groups = new HashMap<>();
      List<Role> macroRoles = new ArrayList<>();
      for (Map.Entry<Role, Set<PermissionEntry>> granted : grantedRoles.entrySet()) {
        Role role = granted.getKey();
        if (Macro.isMacro(role)) {
          macroRoles.add(role);
          continue;
        }
        // Every key matches its set's role (see roleLock); a set that does not would pair this role with another's sids.
        if (!(granted.getValue() instanceof SidSet sids) || sids.role != role) {
          continue;
        }
        for (PermissionEntry entry : sids.sids) {
          if (caseSensitive) {
            exact.computeIfAbsent(entry, e -> new ArrayList<>()).add(role);
            continue;
          }
          Assignment assignment = new Assignment(entry.getSid(), role);
          if (entry.isApplicable(true)) {
            users.computeIfAbsent(userStrategy.keyFor(entry.getSid()), k -> new ArrayList<>()).add(assignment);
          }
          if (entry.isApplicable(false)) {
            groups.computeIfAbsent(groupStrategy.keyFor(entry.getSid()), k -> new ArrayList<>()).add(assignment);
          }
        }
      }
      return new SidIndex(version, caseSensitive, userStrategy, groupStrategy, exact, users, groups,
          List.copyOf(macroRoles), keyCache(userStrategy), keyCache(groupStrategy));
    }

    /**
     * Whether a non-macro role assigned to {@code sid} has an enabled permission from {@code implying}: the same as matching the sid
     * against every role's entries, as {@link #hasPermission} did before the index.
     */
    boolean grants(AuthorizationType type, String sid, boolean principal, Permission[] implying, IdStrategy strategy,
        @CheckForNull ItemScope scope) {
      if (caseSensitive) {
        return anyHas(exact.get(new PermissionEntry(type, sid)), implying, scope)
            || anyHas(exact.get(new PermissionEntry(AuthorizationType.EITHER, sid)), implying, scope);
      }
      List<Assignment> candidates = (principal ? users : groups).get(key(principal ? userKeys : groupKeys, strategy, sid));
      if (candidates != null) {
        for (Assignment candidate : candidates) {
          // Confirms the key match with the strategy's own equality, so the index can never grant more. Identical ids
          // are equal under any strategy, and core's case-insensitive equality lower-cases both ids, so those skip it.
          if (hasAnyEnabled(candidate.role(), implying)
              && (candidate.sid().equals(sid) || strategy.equals(candidate.sid(), sid))
              && (scope == null || scope.covers(candidate.role()))) {
            return true;
          }
        }
      }
      return false;
    }

    /**
     * Whether a non-macro role named in {@code names} is assigned to any of the users or groups, matching sids as
     * {@link #grants} does.
     */
    boolean assignsAny(Set<String> names, List<String> userIds, List<String> groupIds) {
      if (caseSensitive) {
        return anyNamed(names, userIds, AuthorizationType.USER) || anyNamed(names, groupIds, AuthorizationType.GROUP);
      }
      return anyNamed(names, userIds, users, userKeys, userStrategy)
          || anyNamed(names, groupIds, groups, groupKeys, groupStrategy);
    }

    private boolean anyNamed(Set<String> names, List<String> ids, AuthorizationType type) {
      for (String id : ids) {
        if (anyNamed(names, exact.get(new PermissionEntry(type, id)))
            || anyNamed(names, exact.get(new PermissionEntry(AuthorizationType.EITHER, id)))) {
          return true;
        }
      }
      return false;
    }

    private static boolean anyNamed(Set<String> names, @CheckForNull List<Role> roles) {
      if (roles != null) {
        for (Role role : roles) {
          if (names.contains(role.getName())) {
            return true;
          }
        }
      }
      return false;
    }

    private static boolean anyNamed(Set<String> names, List<String> ids, Map<String, List<Assignment>> assignments,
        Map<String, String> keys, IdStrategy strategy) {
      for (String id : ids) {
        List<Assignment> candidates = assignments.get(key(keys, strategy, id));
        if (candidates != null) {
          for (Assignment candidate : candidates) {
            // Confirmed with the strategy's own equality, as in grants
            if (names.contains(candidate.role().getName())
                && (candidate.sid().equals(id) || strategy.equals(candidate.sid(), id))) {
              return true;
            }
          }
        }
      }
      return false;
    }

    private static String key(Map<String, String> keys, IdStrategy strategy, String sid) {
      String key = keys.get(sid);
      if (key == null) {
        key = strategy.keyFor(sid);
        if (keys.size() >= KEY_CACHE_SIZE) {
          keys.clear();
        }
        keys.put(sid, key);
      }
      return key;
    }

    private static boolean anyHas(@CheckForNull List<Role> roles, Permission[] implying,
        @CheckForNull ItemScope scope) {
      if (roles != null) {
        for (Role role : roles) {
          if (hasAnyEnabled(role, implying) && (scope == null || scope.covers(role))) {
            return true;
          }
        }
      }
      return false;
    }
  }

  /**
   * The permission followed by the permissions that imply it, or {@link Jenkins#ADMINISTER} for a dangerous permission.
   * The chain never changes, so it is worked out once per permission; whether each permission is enabled can change,
   * so {@link #hasAnyEnabled} checks that on every use.
   */
  private static Permission[] implyingChain(Permission permission) {
    Permission[] chain = IMPLYING_CHAINS.get(permission);
    if (chain == null) {
      chain = IMPLYING_CHAINS.computeIfAbsent(permission, RoleMap::computeImplyingChain);
    }
    return chain;
  }

  private static Permission[] computeImplyingChain(Permission permission) {
    List<Permission> chain = new ArrayList<>();
    Permission start = PermissionHelper.isDangerous(permission) ? Jenkins.ADMINISTER : permission;
    for (Permission p = start; p != null; p = p.impliedBy) {
      chain.add(p);
    }
    return chain.toArray(new Permission[0]);
  }

  /** Whether the role holds an enabled permission from the chain, without building a set on every check. */
  private static boolean hasAnyEnabled(Role role, Permission[] chain) {
    for (Permission p : chain) {
      if (p.getEnabled() && role.hasPermission(p)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if the {@link RoleMap} contains the given {@link Role}.
   *
   * @param role Role to be checked
   * @return {@code true} if the {@link RoleMap} contains the given role
   */
  public boolean hasRole(@NonNull Role role) {
    return this.grantedRoles.containsKey(role);
  }

  /**
   * Get the ACL for the current {@link RoleMap}.
   *
   * @return ACL for the current {@link RoleMap}
   */
  @SuppressWarnings("checkstyle:AbbreviationAsWordInName")
  public SidACL getACL(RoleType roleType, AccessControlled controlledItem) {
    return new AclImpl(roleType, controlledItem);
  }

  /**
   * The ACL of an item, falling back to {@code root}: the same answers as
   * {@code newMatchingRoleMap(name).getACL(roleType, item).newInheritingACL(root)}.
   *
   * <p>Instead of first collecting the roles that cover the item, which tests every role's pattern, a check looks up
   * the roles assigned to the sid and only tests those against the item, remembering the answers per item name. The
   * ACL is kept and returned again while the same item object is checked, so a repeated check allocates nothing. It is
   * kept through a weak reference, since it holds the item: a deleted item must not stay in memory for as long as its
   * name stays in the cache.
   */
  @Restricted(NoExternalUse.class)
  public ACL getItemAcl(RoleType roleType, AccessControlled item, String name, SidACL root) {
    ItemScope scope = itemScopeCache().get(name, ItemScope::new);
    WeakReference<ItemAcl> kept = scope.acl;
    ItemAcl cached = kept == null ? null : kept.get();
    if (cached == null || cached.item() != item || cached.roleType() != roleType || cached.root() != root) {
      ScopedAcl scoped = new ScopedAcl(roleType, item, scope);
      cached = new ItemAcl(roleType, item, root, scoped.newInheritingACL(root));
      // The returned ACL holds the record, so the record stays reachable while anyone uses the ACL.
      scoped.owner = cached;
      scope.acl = new WeakReference<>(cached);
    }
    return cached.acl();
  }

  /** The ACL {@link #getItemAcl} last built for an item name, with what it was built for. */
  private record ItemAcl(RoleType roleType, AccessControlled item, SidACL root, ACL acl) {
  }

  /**
   * Add the given role to this {@link RoleMap}.
   *
   * @param role The {@link Role} to add
   */
  public void addRole(Role role) {
    synchronized (roleLock) {
      if (grantedRoles.putIfAbsent(role, new SidSet(role, new CopyOnWriteArraySet<>())) == null) {
        roleSetVersion.incrementAndGet();
        invalidateCaches();
      }
    }
  }

  /**
   * Add the given role to this {@link RoleMap} and assign the sids to it.
   * If a role with the same name exists, it is replaced, with its sids, by the given one.
   *
   * @param role The {@link Role} to add
   * @param sids The sids associated with the {@link Role}
   */
  public void addRole(Role role, Set<PermissionEntry> sids) {
    SidSet assigned = new SidSet(role, new CopyOnWriteArraySet<>(sids));
    synchronized (roleLock) {
      grantedRoles.remove(role);
      grantedRoles.put(role, assigned);
      roleSetVersion.incrementAndGet();
      invalidateCaches();
    }
  }

  /**
   * Assign the sid to the given {@link Role}.
   *
   * @param role The {@link Role} to assign the sid to
   * @param sid  The sid to assign
   */
  public void assignRole(Role role, PermissionEntry sid) {
    synchronized (roleLock) {
      Set<PermissionEntry> sids = grantedRoles.get(role);
      if (sids != null) {
        sids.add(sid);
      }
    }
  }

  /**
   * Assign the sid to the given {@link Role}.
   * Assigns are a {@link AuthorizationType#EITHER}
   *
   * @param role The {@link Role} to assign the sid to
   * @param sid  The sid to assign
   *
   * @deprecated use {@link #assignRole(Role, PermissionEntry)}
   */
  @Deprecated
  public void assignRole(Role role, String sid) {
    assignRole(role, new PermissionEntry(AuthorizationType.EITHER, sid));
  }

  /**
   * unAssign the sid from the given {@link Role}.
   *
   * @param role The {@link Role} to unassign the sid to
   * @param sid  The sid to unassign
   */
  public void unAssignRole(Role role, PermissionEntry sid) {
    synchronized (roleLock) {
      Set<PermissionEntry> sids = grantedRoles.get(role);
      if (sids != null) {
        sids.remove(sid);
      }
    }
  }

  /**
   * unAssign the sid from the given {@link Role}.
   * This will only unassign entries of type {@link AuthorizationType#EITHER}.
   *
   * @param role The {@link Role} to unassign the sid to
   * @param sid  The sid to unassign
   * @since 2.6.0
   * @deprecated use {@link #unAssignRole(Role, PermissionEntry)}
   */
  @Deprecated
  public void unAssignRole(Role role, String sid) {
    unAssignRole(role, new PermissionEntry(AuthorizationType.EITHER, sid));
  }

  /**
   * Clear all the sids associated to the given {@link Role}.
   *
   * @param role The {@link Role} for which you want to clear the sids
   */
  public void clearSidsForRole(Role role) {
    synchronized (roleLock) {
      Set<PermissionEntry> sids = grantedRoles.get(role);
      if (sids != null) {
        sids.clear();
      }
    }
  }

  /**
   * Clear all the roles associated to the given sid.
   *
   * @param sid The sid for which you want to clear the {@link Role}s
   */
  public void deleteSids(PermissionEntry sid) {
    synchronized (roleLock) {
      for (Set<PermissionEntry> sids : grantedRoles.values()) {
        sids.remove(sid);
      }
    }
  }

  /**
   * Clear all the roles associated to the given sid.
   * This will only find sids of type {@link AuthorizationType#EITHER}
   *
   * @param sid The sid for which you want to clear the {@link Role}s
   *
   * @deprecated use {@link #deleteSids(PermissionEntry)}
   */
  @Deprecated
  public void deleteSids(String sid) {
    deleteSids(new PermissionEntry(AuthorizationType.EITHER, sid));
  }

  /**
   * Clear specific role associated to the given sid.
   *
   * @param sid      The sid for which you want to clear the {@link Role}s
   * @param rolename The role for which you want to clear the {@link Role}s
   * @since 2.6.0
   */
  public void deleteRoleSid(PermissionEntry sid, String rolename) {
    for (Map.Entry<Role, Set<PermissionEntry>> entry : grantedRoles.entrySet()) {
      Role role = entry.getKey();
      if (role.getName().equals(rolename)) {
        unAssignRole(role, sid);
        break;
      }
    }
  }


  /**
   * Clear specific role associated to the given sid.
   * This will only find sids of type {@link AuthorizationType#EITHER}
   *
   * @param sid      The sid for which you want to clear the {@link Role}s
   * @param rolename The role for which you want to clear the {@link Role}s
   * @since 2.6.0
   * @deprecated use {@link #deleteRoleSid(PermissionEntry, String)}
   */
  @Deprecated
  public void deleteRoleSid(String sid, String rolename) {
    PermissionEntry sidEntry = new PermissionEntry(AuthorizationType.EITHER, sid);
    for (Map.Entry<Role, Set<PermissionEntry>> entry : grantedRoles.entrySet()) {
      Role role = entry.getKey();
      if (role.getName().equals(rolename)) {
        unAssignRole(role, sidEntry);
        break;
      }
    }
  }

  /**
   * Clear all the sids for each {@link Role} of the {@link RoleMap}.
   */
  public void clearSids() {
    for (Map.Entry<Role, Set<PermissionEntry>> entry : this.grantedRoles.entrySet()) {
      Role role = entry.getKey();
      this.clearSidsForRole(role);
    }
  }

  /**
   * Get the {@link Role} object named after the given param.
   *
   * @param name The name of the {@link Role}
   * @return The {@link Role} named after the given param. {@code null} if the role is missing.
   */
  @CheckForNull
  public Role getRole(String name) {
    for (Role role : this.getRoles()) {
      if (role.getName().equals(name)) {
        return role;
      }
    }
    return null;
  }

  /**
   * Removes a {@link Role}.
   *
   * @param role The {@link Role} which shall be removed
   */
  public void removeRole(Role role) {
    synchronized (roleLock) {
      grantedRoles.remove(role);
      roleSetVersion.incrementAndGet();
      invalidateCaches();
    }
  }

  /**
   * Get an unmodifiable sorted map containing {@link Role}s and their assigned sids.
   *
   * @return An unmodifiable sorted map containing the {@link Role}s and their associated sids
   */
  public SortedMap<Role, Set<PermissionEntry>> getGrantedRolesEntries() {
    return Collections.unmodifiableSortedMap(this.grantedRoles);
  }

  /**
   * Get an unmodifiable sorted map containing {@link Role}s and their assigned sids.
   * All types are returned to keep the api as compatible as possible.
   *
   * @return An unmodifiable sorted map containing the {@link Role}s and their associated sids
   * @deprecated use {@link #getGrantedRolesEntries()}
   */
  @Deprecated
  public SortedMap<Role, Set<String>> getGrantedRoles() {
    SortedMap<Role, Set<String>> ret = new TreeMap<>();
    for (Map.Entry<Role, Set<PermissionEntry>> entry : this.grantedRoles.entrySet()) {
      Set<String> allGrants = entry.getValue().stream().map(PermissionEntry::getSid).collect(Collectors.toSet());
      ret.put(entry.getKey(), allGrants);
    }
    return ret;
  }

  /**
   * Get an unmodifiable set containing all the {@link Role}s of this {@link RoleMap}.
   *
   * @return An unmodifiable set containing the {@link Role}s
   */
  public Set<Role> getRoles() {
    return Collections.unmodifiableSet(this.grantedRoles.keySet());
  }

  /**
   * Get all the sids referenced in this {@link RoleMap}, minus the {@code Anonymous} sid.
   * All types are returned to keep the api as compatible as possible.
   *
   * @return A sorted set containing all the sids, minus the {@code Anonymous} sid
   * @deprecated use {@link #getSidEntries()}
   */
  @Deprecated
  public SortedSet<String> getSids() {
    return getSids(false);
  }

  /**
   * Get all the sids referenced in this {@link RoleMap}.
   * All types are returned to keep the api as compatible as possible.
   *
   * @param includeAnonymous True if you want the {@code Anonymous} sid to be included in the set
   * @return A sorted set containing all the sids
   * @deprecated use {@link #getSidEntries(Boolean)}
   */
  @Deprecated
  public SortedSet<String> getSids(Boolean includeAnonymous) {
    SortedSet<String> ret = new TreeSet<>(this.getSidEntries(includeAnonymous)
        .stream().map(PermissionEntry::getSid).collect(Collectors.toSet()));
    return ret;
  }

  /**
   * Get all the sids referenced in this {@link RoleMap}, minus the {@code Anonymous} sid.
   *
   * @return A sorted set containing all the sids, minus the {@code Anonymous} sid
   */
  public SortedSet<PermissionEntry> getSidEntries() {
    return this.getSidEntries(false);
  }

  /**
   * Get all the sids referenced in this {@link RoleMap}.
   *
   * @param includeAnonymous True if you want the {@code Anonymous} sid to be included in the set
   * @return A sorted set containing all the sids
   */
  public SortedSet<PermissionEntry> getSidEntries(Boolean includeAnonymous) {
    TreeSet<PermissionEntry> sids = new TreeSet<>();
    for (Map.Entry<Role, Set<PermissionEntry>> entry : this.grantedRoles.entrySet()) {
      sids.addAll(entry.getValue());
    }
    // Remove the anonymous sid if asked to
    if (!includeAnonymous) {
      sids.remove(new PermissionEntry(AuthorizationType.USER, "anonymous"));
    }
    return Collections.unmodifiableSortedSet(sids);
  }

  /**
   * Get all the permission entries assigned to the {@link Role} named after the {@code roleName} param.
   *
   * @param roleName The name of the role
   * @return A sorted set containing all the sids. {@code null} if the role is missing.
   */
  @CheckForNull
  public Set<PermissionEntry> getSidEntriesForRole(String roleName) {
    Role role = this.getRole(roleName);
    if (role != null) {
      return Collections.unmodifiableSet(this.grantedRoles.get(role));
    }
    return null;
  }

  /**
   * Get all the sids assigned to the {@link Role} named after the {@code roleName} param.
   * All types are returned to keep the api as compatible as possible.
   *
   * @param roleName The name of the role
   * @return A sorted set containing all the sids. {@code null} if the role is missing.
   * @deprecated use {@link #getSidEntriesForRole(String)}
   */
  @CheckForNull
  @Deprecated
  public Set<String> getSidsForRole(String roleName) {
    Role role = this.getRole(roleName);
    if (role != null) {
      Set<PermissionEntry> ret = this.grantedRoles.get(role);
      return ret.stream().map(PermissionEntry::getSid).collect(Collectors.toSet());
    }
    return null;
  }

  /**
   * Get all roles associated with the given User.
   *
   * @param user The User for which to get the roles
   * @return a set of roles
   * @throws UsernameNotFoundException when user is not found
   */
  @NonNull
  public Set<String> getRolesForUser(User user) throws UsernameNotFoundException {
    return getRolesForAuth(user.impersonate2());
  }

  /**
   * Get all roles associated with the given Authentication.
   *
   * @param auth The Authentication for which to get the roles
   * @return a set of roles
   */
  @NonNull
  @Restricted(NoExternalUse.class)
  public Set<String> getRolesForAuth(Authentication auth) {
    PermissionEntry userEntry = new PermissionEntry(
        AuthorizationType.USER, Objects.requireNonNull(auth.getPrincipal(), "principal").toString());
    Set<String> roleSet = new HashSet<>(getRolesForSidEntry(userEntry));
    for (GrantedAuthority group : auth.getAuthorities()) {
      String authority = group.getAuthority();
      if (authority != null) {
        PermissionEntry groupEntry = new PermissionEntry(AuthorizationType.GROUP, authority);
        roleSet.addAll(getRolesForSidEntry(groupEntry));
      }
    }
    return roleSet;
  }

  /**
   * Whether any of some roles is assigned to a user, directly or through one of their groups. Assignments match as in
   * permission checks: with the id strategies of the security realm, including entries that can be a user or a group, and
   * roles assigned to {@code anonymous} count for everyone.
   *
   * @param roleNames the names of the roles
   * @param auth the user
   */
  @Restricted(NoExternalUse.class)
  public boolean isAnyRoleAssigned(@NonNull Collection<String> roleNames, @NonNull Authentication auth) {
    Set<String> names = new HashSet<>(roleNames);
    if (names.isEmpty()) {
      return false;
    }
    List<String> groups = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).filter(Objects::nonNull)
        .toList();
    if (Settings.TREAT_USER_AUTHORITIES_AS_ROLES) {
      for (String group : groups) {
        if (names.contains(group) && getRole(group) != null) {
          return true;
        }
      }
    }
    List<String> users = List.of(auth.getName(), ACL.ANONYMOUS_USERNAME);
    SecurityRealm securityRealm = Jenkins.get().getSecurityRealm();
    SidIndex index = sidIndex(securityRealm);
    if (index != null) {
      if (!index.assignsAny(names, users, groups)) {
        // Macro roles are left out of the index
        return isAnyAssigned(index.macroRoles(), names, users, groups, securityRealm);
      }
      if (index.version() == grantVersion.get()) {
        return true;
      }
      // Roles or sids changed during the check, so the assignment found may be gone: decide from the current roles.
    }
    return isAnyAssigned(getRoles(), names, users, groups, securityRealm);
  }

  /**
   * {@link #isAnyRoleAssigned} by comparing the sids of each named role, as {@link #hasPermission} does without the
   * {@link SidIndex}.
   */
  private boolean isAnyAssigned(Collection<Role> roles, Set<String> names, List<String> users, List<String> groups,
      SecurityRealm securityRealm) {
    IdStrategy userStrategy = securityRealm.getUserIdStrategy();
    IdStrategy groupStrategy = securityRealm.getGroupIdStrategy();
    for (Role role : roles) {
      Set<PermissionEntry> entries = names.contains(role.getName()) ? sidsOf(role) : null;
      if (entries == null) {
        continue;
      }
      for (PermissionEntry entry : entries) {
        if (entry.isApplicable(true) && matchesAny(entry.getSid(), users, userStrategy)
            || entry.isApplicable(false) && matchesAny(entry.getSid(), groups, groupStrategy)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean matchesAny(String sid, List<String> ids, IdStrategy strategy) {
    for (String id : ids) {
      if (sid.equals(id) || !FORCE_CASE_SENSITIVE && strategy.equals(sid, id)) {
        return true;
      }
    }
    return false;
  }

  private Set<String> getRolesForSidEntry(PermissionEntry entry) {

    Set<String> roleSet = new HashSet<>();
    new RoleWalker() {
      @Override
      public void perform(Role current) {
        Set<PermissionEntry> sids = sidsOf(current);
        if (sids != null && sids.contains(entry)) {
          roleSet.add(current.getName());
        }
      }
    };

    return roleSet;
  }

  /** Called after roles or their sids changed. */
  private void invalidateCaches() {
    grantVersion.incrementAndGet();
    clearMatchingRoleMapCache();
  }

  private void clearMatchingRoleMapCache() {
    Cache<String, RoleMap> cache = matchingRoleMapCache;
    if (cache != null) {
      cache.invalidateAll();
    }
  }

  private Cache<String, ItemScope> itemScopeCache() {
    Cache<String, ItemScope> cache = itemScopeCache;
    if (cache == null) {
      synchronized (cacheLock) {
        cache = itemScopeCache;
        if (cache == null) {
          cache = Caffeine.newBuilder().maximumSize(2048).executor(Runnable::run).build();
          itemScopeCache = cache;
        }
      }
    }
    return cache;
  }

  private Cache<String, RoleMap> matchingRoleMapCache() {
    Cache<String, RoleMap> cache = matchingRoleMapCache;
    if (cache == null) {
      synchronized (cacheLock) {
        cache = matchingRoleMapCache;
        if (cache == null) {
          cache = Caffeine.newBuilder().maximumSize(2048).executor(Runnable::run).build();
          matchingRoleMapCache = cache;
        }
      }
    }
    return cache;
  }

  private Cache<String, UserDetails> userDetailsCache() {
    Cache<String, UserDetails> cache = userDetailsCache;
    if (cache == null) {
      synchronized (cacheLock) {
        cache = userDetailsCache;
        if (cache == null) {
          cache = Caffeine.newBuilder().maximumSize(Settings.USER_DETAILS_CACHE_MAX_SIZE)
              .expireAfterWrite(Settings.USER_DETAILS_CACHE_EXPIRATION_TIME_SEC, TimeUnit.SECONDS).build();
          userDetailsCache = cache;
        }
      }
    }
    return cache;
  }

  /**
   * Create a sub-map of this {@link RoleMap} containing {@link Role}s that are applicable on the given
   * {@code itemNamePrefix}.
   *
   * @param itemNamePrefix the name of the {@link hudson.model.AbstractItem} or {@link hudson.model.Computer}
   * @return A {@link RoleMap} containing roles that are applicable on the itemNamePrefix
   */
  public RoleMap newMatchingRoleMap(String itemNamePrefix) {
    return newMatchingRoleMap(itemNamePrefix, UnaryOperator.identity());
  }

  /** {@code onBuilt} sees every map built for the cache before it is stored, so tests can change roles meanwhile. */
  RoleMap newMatchingRoleMap(String itemNamePrefix, UnaryOperator<RoleMap> onBuilt) {
    Cache<String, RoleMap> cache = matchingRoleMapCache();
    long version = grantVersion.get();
    RoleMap map = cache.get(itemNamePrefix, name -> onBuilt.apply(createMatchingRoleMap(name, version)));
    if (map.builtFromVersion < version) {
      map = onBuilt.apply(createMatchingRoleMap(itemNamePrefix, version));
      cache.put(itemNamePrefix, map);
    }
    return map;
  }

  /** {@code version} is read before matching, so a change made while matching makes the result count as stale. */
  private RoleMap createMatchingRoleMap(String itemNamePrefix, long version) {
    RoleMap map = createMatchingRoleMap(itemNamePrefix, matchIndex());
    map.builtFromVersion = version;
    return map;
  }

  /** Matches the roles in {@code index}, which can be older than the current roles if they changed meanwhile. */
  RoleMap createMatchingRoleMap(String itemNamePrefix, MatchIndex index) {
    SortedMap<Role, Set<PermissionEntry>> roleMap = new TreeMap<>();
    for (Role role : index.patternRoles()) {
      if (role.matches(itemNamePrefix)) {
        putGranted(roleMap, role);
      }
    }
    if (!index.folderRoles().isEmpty()) {
      // A folder covers the item when it equals the item's full name or a prefix of it ending just before a '/'.
      int longest = index.longestFolder();
      for (int slash = itemNamePrefix.indexOf('/'); slash != -1 && slash <= longest;
          slash = itemNamePrefix.indexOf('/', slash + 1)) {
        putGranted(roleMap, index.folderRoles().get(itemNamePrefix.substring(0, slash)));
      }
      if (itemNamePrefix.length() <= longest) {
        putGranted(roleMap, index.folderRoles().get(itemNamePrefix));
      }
    }
    return new RoleMap(roleMap);
  }

  private void putGranted(SortedMap<Role, Set<PermissionEntry>> roleMap, @CheckForNull List<Role> roles) {
    if (roles != null) {
      for (Role role : roles) {
        putGranted(roleMap, role);
      }
    }
  }

  /** Adds the role with its sids, unless it was removed or replaced since the index was built. */
  private void putGranted(SortedMap<Role, Set<PermissionEntry>> roleMap, Role role) {
    Set<PermissionEntry> sids = sidsOf(role);
    if (sids != null) {
      roleMap.put(role, sids);
    }
  }

  /**
   * The sids assigned to exactly this role, as a plain set that reads without the overhead of {@link SidSet}, or
   * {@code null} if the role was removed. Roles compare by name only, so a same-name role that replaced this one, with
   * a different scope or permissions, counts as removed: its sids must not be paired with this role.
   */
  @CheckForNull
  private Set<PermissionEntry> sidsOf(Role role) {
    return grantedRoles.get(role) instanceof SidSet sids && sids.role == role ? sids.sids : null;
  }

  MatchIndex matchIndex() {
    long version = roleSetVersion.get();
    MatchIndex index = matchIndex;
    if (index == null || index.version() != version) {
      Map<String, List<Role>> folderRoles = new HashMap<>();
      List<Role> patternRoles = new ArrayList<>();
      int longest = 0;
      for (Role role : grantedRoles.keySet()) {
        SortedSet<String> folders = role.getFolders();
        if (folders != null) {
          for (String folder : folders) {
            // A folder inside another folder of the same role adds no items, only another lookup that finds the role.
            if (!hasAncestorIn(folder, folders)) {
              folderRoles.computeIfAbsent(folder, f -> new ArrayList<>()).add(role);
              longest = Math.max(longest, folder.length());
            }
          }
        } else {
          patternRoles.add(role);
        }
      }
      index = new MatchIndex(version, Map.copyOf(folderRoles), List.copyOf(patternRoles), longest);
      matchIndex = index;
    }
    return index;
  }

  private static boolean hasAncestorIn(String folder, Set<String> folders) {
    for (int slash = folder.indexOf('/'); slash != -1; slash = folder.indexOf('/', slash + 1)) {
      if (folders.contains(folder.substring(0, slash))) {
        return true;
      }
    }
    return false;
  }

  /**
   * A role's assigned sids. Changes, including those made through {@link #getGrantedRolesEntries()}, invalidate what
   * this map derived from the sids, even when the change fails part way. {@link #role} is always the key the set is
   * stored under, see {@link #roleLock}.
   */
  private final class SidSet extends AbstractSet<PermissionEntry> {
    private final Role role;
    private final Set<PermissionEntry> sids;

    SidSet(Role role, Set<PermissionEntry> sids) {
      this.role = role;
      this.sids = sids;
    }

    @Override
    public int size() {
      return sids.size();
    }

    @Override
    public boolean isEmpty() {
      return sids.isEmpty();
    }

    @Override
    public boolean contains(Object o) {
      return sids.contains(o);
    }

    @Override
    public boolean add(PermissionEntry entry) {
      synchronized (roleLock) {
        return changed(sids.add(entry));
      }
    }

    @Override
    public boolean remove(Object o) {
      synchronized (roleLock) {
        return changed(sids.remove(o));
      }
    }

    // Changes take roleLock first, like the methods of RoleMap that change sids, so the two cannot deadlock on the lock
    // of a copy-on-write set, for example through a removeIf predicate that assigns a role. Bulk changes invalidate even
    // when nothing changed or they failed part way: comparing before and after could miss a removal that a concurrent
    // addition cancelled out.

    @Override
    public boolean addAll(Collection<? extends PermissionEntry> c) {
      synchronized (roleLock) {
        try {
          return sids.addAll(c);
        } finally {
          invalidateCaches();
        }
      }
    }

    @Override
    public boolean removeAll(Collection<?> c) {
      synchronized (roleLock) {
        try {
          return sids.removeAll(c);
        } finally {
          invalidateCaches();
        }
      }
    }

    @Override
    public boolean retainAll(Collection<?> c) {
      synchronized (roleLock) {
        try {
          return sids.retainAll(c);
        } finally {
          invalidateCaches();
        }
      }
    }

    @Override
    public boolean removeIf(Predicate<? super PermissionEntry> filter) {
      synchronized (roleLock) {
        try {
          return sids.removeIf(filter);
        } finally {
          invalidateCaches();
        }
      }
    }

    @Override
    public void clear() {
      synchronized (roleLock) {
        try {
          sids.clear();
        } finally {
          invalidateCaches();
        }
      }
    }

    @Override
    public Iterator<PermissionEntry> iterator() {
      Iterator<PermissionEntry> iterator = sids.iterator();
      return new Iterator<>() {
        @Override
        public boolean hasNext() {
          return iterator.hasNext();
        }

        @Override
        public PermissionEntry next() {
          return iterator.next();
        }

        @Override
        public void remove() {
          synchronized (roleLock) {
            iterator.remove();
            invalidateCaches();
          }
        }
      };
    }

    private boolean changed(boolean changed) {
      if (changed) {
        invalidateCaches();
      }
      return changed;
    }
  }

  /**
   * The roles of this map split for matching: folder-scoped roles by each of their folders not inside another of them,
   * and every other role.
   *
   * @param version       {@link #roleSetVersion} when this index was built
   * @param folderRoles   folder-scoped roles by folder full name
   * @param patternRoles  roles that match by regular expression
   * @param longestFolder length of the longest folder, so longer prefixes of an item name are not looked up
   */
  record MatchIndex(long version, Map<String, List<Role>> folderRoles, List<Role> patternRoles,
      int longestFolder) {
  }

  /**
   * Get all job names matching the given pattern, viewable to the requesting user.
   *
   * @param pattern Pattern to match against
   * @param maxJobs Max matching jobs to look for
   * @return List of matching job names
   * @deprecated No replacement available. It was never intended for public usage.
   */
  @Deprecated
  public static List<String> getMatchingJobNames(Pattern pattern, int maxJobs) {
    List<String> matchingJobNames = new ArrayList<>();
    for (Item i : Jenkins.get().allItems(Item.class, i -> pattern.matcher(i.getFullName()).matches())) {
      if (matchingJobNames.size() >= maxJobs) {
        break;
      }
      matchingJobNames.add(i.getFullName());
    }
    return matchingJobNames;
  }

  /**
   * Get all job names matching the given pattern, viewable to the requesting user.
   *
   * @param matchedItems List that will take the matched item names
   * @param pattern      Pattern to match against
   * @param maxJobs      Max matching jobs to look for
   * @return Number of matched jobs
   */
  @Restricted(NoExternalUse.class)
  static int getMatchingItemNames(@NonNull List<String> matchedItems, Pattern pattern, int maxJobs) {
    int count = 0;
    for (Item i : Jenkins.get().allItems(Item.class, i -> pattern.matcher(i.getFullName()).matches())) {
      if (matchedItems.size() < maxJobs) {
        matchedItems.add(i.getFullDisplayName());
      }
      count++;
    }
    return count;
  }

  /**
   * Get all agent names matching the given pattern, viewable to the requesting user.
   *
   * @param pattern   Pattern to match against
   * @param maxAgents Max matching agents to look for
   * @return List of matching agent names
   * @deprecated No replacement available. It was never intended for public usage.
   */
  @Deprecated
  public static List<String> getMatchingAgentNames(Pattern pattern, int maxAgents) {
    List<String> matchingAgentNames = new ArrayList<>();
    for (Node node : Jenkins.get().getNodes()) {
      if (pattern.matcher(node.getNodeName()).matches()) {
        matchingAgentNames.add(node.getNodeName());
        if (matchingAgentNames.size() >= maxAgents) {
          break;
        }
      }
    }
    return matchingAgentNames;
  }

  /**
   * Get the number of agent names matching the given pattern, viewable to the requesting user.
   *
   * @param matchingAgentNames List that will take the matched agent names
   * @param pattern   Pattern to match against
   * @param maxAgents Max matching agents to look for
   * @return Number of matching agent names
   */
  @Restricted(NoExternalUse.class)
  static int getMatchingAgentNames(@NonNull List<String> matchingAgentNames, Pattern pattern, int maxAgents) {
    int count = 0;
    for (Node node : Jenkins.get().getNodes()) {
      if (pattern.matcher(node.getNodeName()).matches()) {
        if (matchingAgentNames.size() < maxAgents) {
          matchingAgentNames.add(node.getNodeName());
        }
        count++;
      }
    }
    return count;
  }

  /**
   * The Acl class that will delegate the permission check to the {@link RoleMap} object.
   */
  private class AclImpl extends SidACL {

    AccessControlled item;
    RoleType roleType;

    public AclImpl(RoleType roleType, AccessControlled item) {
      this.item = item;
      this.roleType = roleType;
    }

    /** Whether this map grants the permission to the sid on {@link #item}. */
    boolean grants(AuthorizationType type, String sidName, Permission permission) {
      return RoleMap.this.hasPermission(type, sidName, permission, roleType, item);
    }

    /**
     * Checks if the sid has the given permission.
     * <p>
     * Actually only delegate the check to the {@link RoleMap} instance.
     * </p>
     *
     * @param sid        The sid to check
     * @param permission The permission to check
     * @return True if the sid has the given permission
     */
    @Override
    @CheckForNull
    protected Boolean hasPermission(Sid sid, Permission permission) {
      AuthorizationType type = sid instanceof PrincipalSid ? AuthorizationType.USER : AuthorizationType.GROUP;
      String sidName = toString(sid);
      if (grants(type, sidName, permission)) {
        if (item instanceof Item) {
          final ItemGroup parent = ((Item) item).getParent();
          if (parent instanceof Item && (Item.DISCOVER.equals(permission) || Item.READ.equals(permission))
              && shouldCheckParentPermissions()) {
            // For READ and DISCOVER permission checks, do the same permission check on the
            // parent
            Permission requiredPermissionOnParent = permission == Item.DISCOVER ? Item.DISCOVER : Item.READ;
            if (!((Item) parent).hasPermission(requiredPermissionOnParent)) {
              return null;
            }
          }
        }
        return true;
      }
      // For Item.CREATE
      // We need to find out if the given user has anywhere permission to create something
      // not just in the current roletype, this can only reliably work when the project naming
      // strategy is set to the role based naming strategy
      if (permission == Item.CREATE && item == null) {
        AuthorizationStrategy auth = Jenkins.get().getAuthorizationStrategy();
        ProjectNamingStrategy pns = Jenkins.get().getProjectNamingStrategy();
        if (auth instanceof RoleBasedAuthorizationStrategy && pns instanceof RoleBasedProjectNamingStrategy) {
          RoleBasedAuthorizationStrategy rbas = (RoleBasedAuthorizationStrategy) auth;
          RoleMap roleMapProject = rbas.getRoleMap(RoleType.Project);
          if (roleMapProject.hasPermission(type, sidName, permission, RoleType.Project, item)) {
            return true;
          }
        }
      }

      return null;
    }
  }

  /** {@link AclImpl} for one item of a map holding the roles of every item, see {@link #getItemAcl}. */
  private final class ScopedAcl extends AclImpl {
    private final ItemScope scope;
    /** The {@link ItemAcl} this ACL is kept in, see {@link #getItemAcl}. */
    @CheckForNull
    @SuppressFBWarnings(value = "URF_UNREAD_FIELD", justification = "Only keeps the ItemAcl reachable")
    private ItemAcl owner;

    ScopedAcl(RoleType roleType, AccessControlled item, ItemScope scope) {
      super(roleType, item);
      this.scope = scope;
    }

    @Override
    boolean grants(AuthorizationType type, String sidName, Permission permission) {
      return hasPermissionInScope(scope, type, sidName, permission, roleType, item);
    }
  }

  /**
   * Which roles cover one item, worked out for a role the first time a check needs it. Whether a role covers a name
   * depends only on its pattern or folders, which never change, so answers never go stale.
   */
  private static final class ItemScope {
    /** Roles remembered per item. A check only asks about the roles assigned to the sid, so few are ever asked. */
    private static final int MAX_KNOWN = 64;

    final String name;
    private volatile Known known = new Known(new Role[0], new boolean[0]);
    @CheckForNull
    volatile WeakReference<ItemAcl> acl;

    ItemScope(String name) {
      this.name = name;
    }

    boolean covers(Role role) {
      Known current = known;
      for (int i = 0; i < current.roles.length; i++) {
        if (current.roles[i] == role) {
          return current.covers[i];
        }
      }
      boolean covers = role.matches(name);
      int count = current.roles.length;
      // Replaced and removed roles stay known until it is full, so then it starts over rather than keep them.
      Known updated;
      if (count < MAX_KNOWN) {
        Role[] roles = Arrays.copyOf(current.roles, count + 1);
        boolean[] answers = Arrays.copyOf(current.covers, count + 1);
        roles[count] = role;
        answers[count] = covers;
        updated = new Known(roles, answers);
      } else {
        updated = new Known(new Role[] {role}, new boolean[] {covers});
      }
      // Racing updates can drop an answer, which is only worked out again.
      known = updated;
      return covers;
    }

    List<Role> covered(List<Role> roles) {
      if (roles.isEmpty()) {
        return roles;
      }
      List<Role> covered = new ArrayList<>();
      for (Role role : roles) {
        if (covers(role)) {
          covered.add(role);
        }
      }
      return covered;
    }
  }

  /** Roles compared by identity, since a role's hash code changes with its permissions, and whether each covers. */
  private static final class Known {
    final Role[] roles;
    final boolean[] covers;

    Known(Role[] roles, boolean[] covers) {
      this.roles = roles;
      this.covers = covers;
    }
  }

  private static boolean shouldCheckParentPermissions() {
    // TODO Switch to SystemProperties in 2.236+
    String propertyName = RoleMap.class.getName() + ".checkParentPermissions";
    String value = System.getProperty(propertyName);
    if (value == null) {
      return true;
    }
    return Boolean.parseBoolean(value);
  }

  /**
   * A class to walk through all the {@link RoleMap}'s roles and perform an action on each one.
   */
  private abstract class RoleWalker {
    boolean shouldAbort = false;

    RoleWalker() {
      this(RoleMap.this.getRoles());
    }

    RoleWalker(Collection<Role> roles) {
      walk(roles);
    }

    /**
     * Aborts the iterations. The method can be used from RoleWalker callbacks to preemptively abort the execution loops on
     * some conditions.
     *
     * @since 2.10
     */
    public void abort() {
      this.shouldAbort = true;
    }

    /**
     * Walk through the roles.
     */
    public void walk() {
      walk(RoleMap.this.getRoles());
    }

    private void walk(Collection<Role> roles) {
      for (Role current : roles) {
        perform(current);
        if (shouldAbort) {
          break;
        }
      }
    }

    /**
     * The method to implement which will be called on each {@link Role}.
     */
    public abstract void perform(Role current);
  }
}
