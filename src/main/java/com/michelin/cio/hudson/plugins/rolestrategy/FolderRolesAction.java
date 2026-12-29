/*
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins project contributors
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

import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.model.AbstractItem;
import hudson.model.Action;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Items;
import hudson.security.AuthorizationStrategy;
import hudson.security.Permission;
import hudson.security.PermissionGroup;
import hudson.security.SecurityRealm;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import net.sf.json.JSON;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.rolestrategy.permissions.PermissionHelper;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerProxy;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.GET;

/**
 * Role management from a folder, for people who may configure the folder but not administer roles globally.
 *
 * <p>Only item roles scoped to this folder or to folders inside it can be seen and changed here, so whatever is done
 * from a folder cannot reach anything outside it. Pattern roles never qualify: a regular expression cannot be shown to
 * stay inside the folder. A role also has to grant only permissions the current user holds on the folder, and must not
 * take its permissions from a template (templates are managed globally and can change), so nobody can hand out more
 * than they have themselves. Roles in scope that fail either test are shown read-only.
 *
 * <p>Available only while {@link RoleBasedAuthorizationStrategy#isFolderRoleManagement()} is enabled.
 *
 * <p>The REST endpoints mirror the ones of {@link RoleBasedAuthorizationStrategy} that the Manage Roles and Assign Roles
 * pages use, so those pages work unchanged against {@code <folder>/role-strategy}.
 */
@Restricted(NoExternalUse.class)
public class FolderRolesAction implements Action, StaplerProxy {

  static final String URL_NAME = "role-strategy";

  private final AbstractItem folder;

  FolderRolesAction(@NonNull AbstractItem folder) {
    if (!(folder instanceof ItemGroup)) {
      throw new IllegalArgumentException(folder.getFullName() + " is not a folder");
    }
    this.folder = folder;
  }

  @NonNull
  public AbstractItem getFolder() {
    return folder;
  }

  @CheckForNull
  @Override
  public String getIconFileName() {
    return strategy() != null && folder.hasPermission(Item.CONFIGURE) ? "symbol-lock-closed-outline plugin-ionicons-api"
        : null;
  }

  @Override
  public String getDisplayName() {
    return Messages.FolderRolesAction_DisplayName();
  }

  @Override
  public String getUrlName() {
    return URL_NAME;
  }

  /**
   * Every page and endpoint of this action is reached through here, so none of them can be served to someone who may
   * not configure the folder.
   */
  @Override
  public Object getTarget() {
    checkAccess();
    return this;
  }

  /** The strategy, or {@code null} unless it is role-based with folder role management enabled. */
  @CheckForNull
  static RoleBasedAuthorizationStrategy strategy() {
    AuthorizationStrategy strategy = Jenkins.get().getAuthorizationStrategy();
    return strategy instanceof RoleBasedAuthorizationStrategy rbas && rbas.isFolderRoleManagement() ? rbas : null;
  }

  @NonNull
  private RoleBasedAuthorizationStrategy checkAccess() {
    RoleBasedAuthorizationStrategy strategy = strategy();
    if (strategy == null) {
      throw HttpResponses.notFound();
    }
    folder.checkPermission(Item.CONFIGURE);
    return strategy;
  }

  private String scope() {
    return folder.getFullName();
  }

  /** Whether the item with the given full name is this folder or inside it, compared by whole path segments. */
  boolean isWithinScope(@NonNull String fullName) {
    String scope = scope();
    return fullName.equals(scope) || fullName.startsWith(scope + "/");
  }

  /** Whether the role applies to nothing outside this folder. */
  boolean isInScope(@NonNull Role role) {
    Set<String> folders = role.getFolders();
    return folders != null && !folders.isEmpty() && folders.stream().allMatch(this::isWithinScope);
  }

  /**
   * The permissions the current user may grant from this folder: item permissions the Manage Roles page offers that
   * the user holds on the folder.
   */
  @NonNull
  Set<Permission> grantablePermissions() {
    RoleBasedAuthorizationStrategy.DescriptorImpl descriptor = RoleBasedAuthorizationStrategy.DESCRIPTOR;
    Set<Permission> grantable = new HashSet<>();
    for (PermissionGroup group : descriptor.getGroups(RoleBasedAuthorizationStrategy.PROJECT)) {
      for (Permission p : group.getPermissions()) {
        if (descriptor.showPermission(RoleBasedAuthorizationStrategy.PROJECT, p) && folder.hasPermission(p)) {
          grantable.add(p);
        }
      }
    }
    return grantable;
  }

  boolean isManageable(@NonNull Role role, @NonNull Set<Permission> grantable) {
    return isInScope(role) && Util.fixEmptyAndTrim(role.getTemplateName()) == null
        && grantable.containsAll(role.getPermissions());
  }

  private RoleMap itemRoles(RoleBasedAuthorizationStrategy strategy) {
    return strategy.getRoleMap(RoleType.Project);
  }

  private List<Role> rolesInScope(RoleBasedAuthorizationStrategy strategy) {
    return itemRoles(strategy).getRoles().stream().filter(this::isInScope).sorted().collect(Collectors.toList());
  }

  private List<Role> manageableRoles(RoleBasedAuthorizationStrategy strategy, Set<Permission> grantable) {
    return itemRoles(strategy).getRoles().stream().filter(r -> isManageable(r, grantable)).sorted()
        .collect(Collectors.toList());
  }

  /**
   * Bootstrap JSON for the Manage Roles page in folder mode. Only the item role tab is shown, with the roles in scope;
   * each says whether it can be changed from here.
   *
   * @return JSON in the shape of {@link RoleStrategyConfig#getManageRolesBootstrapJson()}
   */
  public String getManageRolesBootstrapJson() {
    final RoleBasedAuthorizationStrategy strategy = checkAccess();
    final Set<Permission> grantable = grantablePermissions();
    JSONObject result = new JSONObject();
    result.put(RoleBasedAuthorizationStrategy.GLOBAL, hiddenRoleType());
    result.put(RoleBasedAuthorizationStrategy.SLAVE, hiddenRoleType());
    JSONObject items = new JSONObject();
    items.put("visible", true);
    items.put("canEdit", true);
    items.put("permissionGroups", RoleStrategyConfig.permissionGroupsToJson(RoleBasedAuthorizationStrategy.DESCRIPTOR,
        RoleBasedAuthorizationStrategy.PROJECT));
    JSONArray roles = new JSONArray();
    for (Role role : rolesInScope(strategy)) {
      JSONObject json = RoleStrategyConfig.roleToJson(role, RoleType.Project);
      json.put("canEdit", isManageable(role, grantable));
      roles.add(json);
    }
    items.put("roles", roles);
    result.put(RoleBasedAuthorizationStrategy.PROJECT, items);
    result.put("templates", new JSONArray());
    result.put("folderScope", scope());
    result.put("grantablePermissionIds", grantable.stream().map(Permission::getId).sorted().collect(Collectors.toList()));
    return result.toString();
  }

  /**
   * Bootstrap JSON for the Assign Roles page in folder mode. It lists only the roles that can be changed from here, and
   * for each user or group only those of its assignments, so assignments made elsewhere are neither shown nor touched.
   *
   * @return JSON in the shape of {@link RoleStrategyConfig#getAssignRolesBootstrapJson()}
   */
  public String getAssignRolesBootstrapJson() {
    RoleBasedAuthorizationStrategy strategy = checkAccess();
    final List<Role> manageable = manageableRoles(strategy, grantablePermissions());
    JSONObject result = new JSONObject();
    result.put(RoleBasedAuthorizationStrategy.GLOBAL, hiddenAssignRoleType());
    result.put(RoleBasedAuthorizationStrategy.SLAVE, hiddenAssignRoleType());
    JSONObject items = new JSONObject();
    items.put("visible", true);
    items.put("canEdit", true);
    JSONArray roles = new JSONArray();
    for (Role role : manageable) {
      roles.add(RoleStrategyConfig.roleToJson(role, RoleType.Project));
    }
    items.put("roles", roles);
    items.put("entries", assignmentsToJson(strategy, manageable));
    items.put("permissionGroups", RoleStrategyConfig.permissionGroupsToJson(RoleBasedAuthorizationStrategy.DESCRIPTOR,
        RoleBasedAuthorizationStrategy.PROJECT));
    result.put(RoleBasedAuthorizationStrategy.PROJECT, items);
    result.put("pageSize", RoleStrategyConfig.getMaxRows());
    result.put("canCheckRealm", Jenkins.get().hasPermission(Jenkins.SYSTEM_READ));
    return result.toString();
  }

  /**
   * Whether the Assign Roles dialog can autocomplete users and groups; the realm search needs Overall/SystemRead.
   *
   * @return true when principal search is available to the current user
   */
  public boolean isPrincipalSearchAvailable() {
    return RoleBasedAuthorizationStrategy.DESCRIPTOR.isPrincipalSearchAvailable();
  }

  /**
   * For the URLs of the descriptor endpoints the Assign Roles page uses.
   *
   * @return the class name of the strategy's descriptor
   */
  public String getStrategyDescriptorClassName() {
    return RoleBasedAuthorizationStrategy.class.getName();
  }

  private static JSONObject hiddenRoleType() {
    JSONObject json = new JSONObject();
    json.put("visible", false);
    json.put("canEdit", false);
    json.put("permissionGroups", new JSONArray());
    json.put("roles", new JSONArray());
    return json;
  }

  private static JSONObject hiddenAssignRoleType() {
    JSONObject json = hiddenRoleType();
    json.put("entries", new JSONArray());
    return json;
  }

  private JSONArray assignmentsToJson(RoleBasedAuthorizationStrategy strategy, List<Role> roles) {
    Set<Role> wanted = new HashSet<>(roles);
    Map<PermissionEntry, List<String>> rolesBySid = new TreeMap<>();
    SortedMap<Role, Set<PermissionEntry>> granted = itemRoles(strategy).getGrantedRolesEntries();
    for (Map.Entry<Role, Set<PermissionEntry>> entry : granted.entrySet()) {
      if (!wanted.contains(entry.getKey())) {
        continue;
      }
      for (PermissionEntry sid : entry.getValue()) {
        rolesBySid.computeIfAbsent(sid, k -> new ArrayList<>()).add(entry.getKey().getName());
      }
    }
    JSONArray result = new JSONArray();
    for (Map.Entry<PermissionEntry, List<String>> entry : rolesBySid.entrySet()) {
      JSONObject json = new JSONObject();
      json.put("name", entry.getKey().getSid());
      json.put("type", entry.getKey().getType().toString());
      json.put("roles", entry.getValue());
      result.add(json);
    }
    return result;
  }

  /**
   * Adds or replaces an item role scoped to folders inside this folder. See
   * {@link RoleBasedAuthorizationStrategy#doAddFolderRole}; unlike there, every folder must be this folder or inside
   * it, every permission must be one the current user holds on this folder, templates are not accepted, and a role
   * can only be replaced if it could be changed from here.
   */
  @RequirePOST
  public void doAddFolderRole(@QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String permissionIds,
      @QueryParameter(required = true) String overwrite,
      @QueryParameter(required = true) String folders,
      @QueryParameter(required = false) String template) throws IOException {
    final RoleBasedAuthorizationStrategy strategy = checkAccess();
    StaplerResponse2 rsp = Stapler.getCurrentResponse2();
    String name = Util.fixEmptyAndTrim(roleName);
    if (name == null) {
      rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "A role name is required.");
      return;
    }
    if (Util.fixEmptyAndTrim(template) != null) {
      rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Permission templates cannot be used from a folder.");
      return;
    }
    Set<Permission> permissions = PermissionHelper.fromStrings(Arrays.asList(permissionIds.split(",")), true);
    Role role;
    try {
      role = Role.forFolders(name, Arrays.asList(folders.split(RoleBasedAuthorizationStrategy.NAME_SEPARATOR)),
          permissions, null, null);
    } catch (IllegalArgumentException e) {
      rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "At least one folder is required.");
      return;
    }
    if (!isInScope(role)) {
      rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Every folder must be " + scope() + " or inside it.");
      return;
    }
    final RoleMap roleMap = itemRoles(strategy);
    finish(locked(strategy, grantable -> {
      Set<String> notGrantable = new LinkedHashSet<>();
      for (Permission p : permissions) {
        if (!grantable.contains(p)) {
          notGrantable.add(p.getId());
        }
      }
      if (!notGrantable.isEmpty()) {
        return new Refusal(HttpServletResponse.SC_FORBIDDEN,
            "You can only grant permissions you have on " + scope() + ": " + String.join(", ", notGrantable));
      }
      Role existing = roleMap.getRole(name);
      if (existing == null) {
        roleMap.addRole(role);
        return null;
      }
      if (!Boolean.parseBoolean(overwrite)) {
        return new Refusal(HttpServletResponse.SC_BAD_REQUEST, "A role with name " + name + " already exists.");
      }
      if (!isManageable(existing, grantable)) {
        return cannotChange(name);
      }
      Set<PermissionEntry> sids = roleMap.getSidEntriesForRole(name);
      roleMap.removeRole(existing);
      roleMap.addRole(role, sids != null ? sids : Collections.emptySet());
      return null;
    }));
  }

  /**
   * Removes item roles. Every named role must be one that can be changed from here, otherwise nothing is removed.
   */
  @RequirePOST
  public void doRemoveRoles(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleNames) throws IOException {
    RoleBasedAuthorizationStrategy strategy = checkAccess();
    if (!checkType(type)) {
      return;
    }
    final RoleMap roleMap = itemRoles(strategy);
    finish(locked(strategy, grantable -> {
      List<Role> toRemove = new ArrayList<>();
      for (String roleName : roleNames.split(",")) {
        Role role = manageableRole(roleMap, roleName.trim(), grantable);
        if (role == null) {
          return cannotChange(roleName.trim());
        }
        toRemove.add(role);
      }
      toRemove.forEach(roleMap::removeRole);
      return null;
    }));
  }

  /** Assigns an ambiguous sid; see {@link RoleBasedAuthorizationStrategy#doAssignRole}. */
  @RequirePOST
  public void doAssignRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String sid) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.EITHER, sid), true);
  }

  @RequirePOST
  public void doAssignUserRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String user) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.USER, user), true);
  }

  @RequirePOST
  public void doAssignGroupRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String group) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.GROUP, group), true);
  }

  @RequirePOST
  public void doUnassignRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String sid) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.EITHER, sid), false);
  }

  @RequirePOST
  public void doUnassignUserRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String user) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.USER, user), false);
  }

  @RequirePOST
  public void doUnassignGroupRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String group) throws IOException {
    assign(type, roleName, new PermissionEntry(AuthorizationType.GROUP, group), false);
  }

  private void assign(String type, String roleName, PermissionEntry sid, boolean add) throws IOException {
    RoleBasedAuthorizationStrategy strategy = checkAccess();
    if (!checkType(type)) {
      return;
    }
    final RoleMap roleMap = itemRoles(strategy);
    finish(locked(strategy, grantable -> {
      Role role = manageableRole(roleMap, roleName, grantable);
      if (role == null) {
        return cannotChange(roleName);
      }
      if (add) {
        roleMap.assignRole(role, sid);
      } else {
        roleMap.unAssignRole(role, sid);
      }
      return null;
    }));
  }

  /** Removes an ambiguous sid from every role that can be changed from here; its other assignments are kept. */
  @RequirePOST
  public void doDeleteSid(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String sid) throws IOException {
    deleteSid(type, new PermissionEntry(AuthorizationType.EITHER, sid));
  }

  /** Removes a user from every role that can be changed from here; its other assignments are kept. */
  @RequirePOST
  public void doDeleteUser(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String user) throws IOException {
    deleteSid(type, new PermissionEntry(AuthorizationType.USER, user));
  }

  /** Removes a group from every role that can be changed from here; its other assignments are kept. */
  @RequirePOST
  public void doDeleteGroup(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String group) throws IOException {
    deleteSid(type, new PermissionEntry(AuthorizationType.GROUP, group));
  }

  private void deleteSid(String type, PermissionEntry sid) throws IOException {
    RoleBasedAuthorizationStrategy strategy = checkAccess();
    if (!checkType(type)) {
      return;
    }
    final RoleMap roleMap = itemRoles(strategy);
    finish(locked(strategy, grantable -> {
      for (Role role : manageableRoles(strategy, grantable)) {
        roleMap.unAssignRole(role, sid);
      }
      return null;
    }));
  }

  /** The assignments of the roles that can be changed from here, as the Assign Roles page shows them. */
  @GET
  public void doGetRoleAssignments(@QueryParameter(fixEmpty = true) String type) throws IOException {
    RoleBasedAuthorizationStrategy strategy = checkAccess();
    if (!checkType(type)) {
      return;
    }
    writeJson(assignmentsToJson(strategy, manageableRoles(strategy, grantablePermissions())));
  }

  /**
   * Resolves sids against the security realm; see {@link RoleBasedAuthorizationStrategy#doGetSidsInfo}. Like there,
   * the realm is only asked for callers with Overall/SystemRead, and everyone else gets {@code unknown}.
   */
  @RequirePOST
  public void doGetSidsInfo(@QueryParameter(required = true) String sids) throws IOException {
    checkAccess();
    Jenkins jenkins = Jenkins.get();
    JSONArray items = JSONArray.fromObject(sids);
    if (items.size() > RoleBasedAuthorizationStrategy.MAX_SIDS_PER_REQUEST) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST, "Too many sids requested at once ("
          + items.size() + " > " + RoleBasedAuthorizationStrategy.MAX_SIDS_PER_REQUEST + ")");
      return;
    }
    SecurityRealm realm = jenkins.hasPermission(Jenkins.SYSTEM_READ) ? jenkins.getSecurityRealm() : null;
    JSONArray result = new JSONArray();
    for (Object item : items) {
      JSONObject request = (JSONObject) item;
      result.add(RoleBasedAuthorizationStrategy.sidInfoToJson(request.getString("sid"),
          AuthorizationType.valueOf(request.getString("type")), realm));
    }
    writeJson(result);
  }

  /** Lists this folder and the folders inside it whose full name contains {@code query}, ignoring case. */
  @GET
  public void doGetFolders(@QueryParameter String query, @QueryParameter int max) throws IOException {
    checkAccess();
    final int limit = max > 0 ? max : 20;
    String needle = Util.fixNull(query).trim().toLowerCase(Locale.ROOT);
    List<String> folders = new ArrayList<>();
    if (scope().toLowerCase(Locale.ROOT).contains(needle)) {
      folders.add(scope());
    }
    for (Item item : Items.allItems((ItemGroup<?>) folder, Item.class,
        i -> i instanceof ItemGroup && i.getFullName().toLowerCase(Locale.ROOT).contains(needle))) {
      folders.add(item.getFullName());
    }
    Collections.sort(folders);
    JSONObject result = new JSONObject();
    result.put("folders", folders.subList(0, Math.min(limit, folders.size())));
    result.put("count", folders.size());
    writeJson(result);
  }

  /**
   * Lists what a folder-scoped role on {@code folder} covers: the folder and the items inside it, compared by whole path
   * segments as {@link Role#forFolders} does. This takes a folder name rather than a regular expression like
   * {@link RoleBasedAuthorizationStrategy#doGetMatchingJobs}, because folder roles are the only ones managed here and
   * people who may only configure a folder must not be able to run arbitrary expressions on the controller.
   */
  @GET
  public void doGetItemsInFolder(@QueryParameter(required = true) String folder,
      @QueryParameter int maxItems) throws IOException {
    checkAccess();
    String name = Util.fixNull(folder).trim();
    if (!isWithinScope(name)) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST,
          "The folder must be " + scope() + " or inside it.");
      return;
    }
    List<String> items = new ArrayList<>();
    int count = 0;
    Item item = Jenkins.get().getItemByFullName(name);
    if (item != null) {
      count++;
      items.add(item.getFullName());
      if (item instanceof ItemGroup<?> group) {
        for (Item child : Items.allItems(group, Item.class)) {
          count++;
          if (items.size() < maxItems) {
            items.add(child.getFullName());
          }
        }
      }
    }
    JSONObject result = new JSONObject();
    result.put("matchingJobs", items.subList(0, Math.min(Math.max(maxItems, 0), items.size())));
    result.put("itemCount", count);
    writeJson(result);
  }

  /** Only item roles can be managed from a folder; answers anything else with a 400. */
  private static boolean checkType(@CheckForNull String type) throws IOException {
    if (RoleBasedAuthorizationStrategy.PROJECT.equals(type)) {
      return true;
    }
    Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST,
        "Only item roles can be managed from a folder.");
    return false;
  }

  /**
   * The role with the given name if it can be changed from here, otherwise {@code null}. Callers hold the role lock of
   * the map, so the role is still the one in the map when they change it: roles compare by name, and a role replaced
   * in the meantime by someone else would otherwise receive the change.
   */
  @CheckForNull
  private Role manageableRole(RoleMap roleMap, String roleName, Set<Permission> grantable) {
    Role role = roleMap.getRole(roleName);
    return role != null && isManageable(role, grantable) ? role : null;
  }

  /**
   * Roles that do not exist get the same answer as roles that cannot be changed from here, so the endpoints do not tell
   * which names are in use outside the folder.
   */
  private Refusal cannotChange(String roleName) {
    return new Refusal(HttpServletResponse.SC_FORBIDDEN,
        "The role " + roleName + " cannot be changed from " + scope() + ".");
  }

  /**
   * Runs a change while holding the role locks of the global and the item role maps, which every change to a role or
   * to its assignments takes, after checking again that the user may configure the folder. The action is given the
   * permissions the user holds on the folder at that point, so neither a role nor the user's own permissions can
   * change between the checks the action makes and its change: an administrator revoking a permission while the
   * request waited for the locks is seen. Item permissions come only from those two maps; nothing else takes both
   * locks, so taking them in this order cannot deadlock.
   */
  @CheckForNull
  private Refusal locked(RoleBasedAuthorizationStrategy strategy, Function<Set<Permission>, Refusal> action) {
    return strategy.getRoleMap(RoleType.Global).withRoleLock(() -> itemRoles(strategy).withRoleLock(() -> {
      if (!folder.hasPermission(Item.CONFIGURE)) {
        return new Refusal(HttpServletResponse.SC_FORBIDDEN, "You can no longer configure " + scope() + ".");
      }
      return action.apply(grantablePermissions());
    }));
  }

  /** Why a change was not made: the status and message to answer the request with. */
  private record Refusal(int status, String message) {
  }

  /**
   * Answers the request once the role lock is released: with the refusal if there is one, otherwise by saving the
   * change that was made.
   */
  private static void finish(@CheckForNull Refusal refusal) throws IOException {
    if (refusal != null) {
      Stapler.getCurrentResponse2().sendError(refusal.status(), refusal.message());
      return;
    }
    RoleBasedAuthorizationStrategy.persistChanges();
  }

  private static void writeJson(JSON json) throws IOException {
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    response.setContentType("application/json;charset=UTF-8");
    try (Writer writer = response.getWriter()) {
      json.write(writer);
    }
  }
}
