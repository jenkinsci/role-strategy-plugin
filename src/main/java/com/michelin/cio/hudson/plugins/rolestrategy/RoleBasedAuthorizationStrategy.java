/*
 * The MIT License
 *
 * Copyright (c) 2010-2017, Manufacture Française des Pneumatiques Michelin,
 * Thomas Maurel, Romain Seguy, Synopsys Inc., Oleg Nenashev and contributors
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
import com.thoughtworks.xstream.converters.Converter;
import com.thoughtworks.xstream.converters.MarshallingContext;
import com.thoughtworks.xstream.converters.UnmarshallingContext;
import com.thoughtworks.xstream.io.ExtendedHierarchicalStreamReader;
import com.thoughtworks.xstream.io.HierarchicalStreamReader;
import com.thoughtworks.xstream.io.HierarchicalStreamWriter;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.Functions;
import hudson.Util;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.AbstractItem;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Failure;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Job;
import hudson.model.Node;
import hudson.security.ACL;
import hudson.security.AuthorizationStrategy;
import hudson.security.Permission;
import hudson.security.PermissionGroup;
import hudson.security.PermissionScope;
import hudson.security.SecurityRealm;
import hudson.security.SidACL;
import hudson.util.FormValidation;
import io.jenkins.plugins.authcommons.PrincipalSearch;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.acegisecurity.acls.sid.PrincipalSid;
import org.apache.commons.lang3.StringUtils;
import org.jenkinsci.plugins.rolestrategy.AmbiguousSidsAdminMonitor;
import org.jenkinsci.plugins.rolestrategy.permissions.PermissionHelper;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.DoNotUse;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.GET;
import org.kohsuke.stapler.verb.POST;
import org.springframework.security.access.AccessDeniedException;

/**
 * Role-based authorization strategy.
 *
 * @author Thomas Maurel
 */
public class RoleBasedAuthorizationStrategy extends AuthorizationStrategy {

  private static Logger LOGGER = Logger.getLogger(RoleBasedAuthorizationStrategy.class.getName());

  public static final String GLOBAL = "globalRoles";
  public static final String PROJECT = "projectRoles";
  public static final String SLAVE = "slaveRoles";
  public static final String PERMISSION_TEMPLATES = "permissionTemplates";
  /** Element of the stored configuration for {@link #isFolderRoleManagement()}; older versions skip it. */
  private static final String FOLDER_ROLE_MANAGEMENT = "folderRoleManagement";

  public static final String MACRO_ROLE = "roleMacros";
  public static final String MACRO_USER = "userMacros";

  private final RoleMap agentRoles;
  private final RoleMap globalRoles;
  private final RoleMap itemRoles;
  private Map<String, PermissionTemplate> permissionTemplates;

  /**
   * Whether users who may configure a folder can manage the item roles scoped to it, see {@link FolderRolesAction}.
   * Off unless an administrator opts in, because it lets {@code Job/Configure} hand out permissions.
   */
  private volatile boolean folderRoleManagement;

  /** See {@link #getRootACL()}. {@code null} until first needed. */
  @CheckForNull
  private transient volatile SidACL rootAcl;

  private static final boolean USE_ITEM_AND_AGENT_ROLES = SystemProperties.getBoolean(
            RoleBasedAuthorizationStrategy.class.getName() + ".useItemAndAgentRoles", false);

  /**
   * Create new RoleBasedAuthorizationStrategy.
   */
  public RoleBasedAuthorizationStrategy() {
    agentRoles = new RoleMap();
    globalRoles = new RoleMap();
    itemRoles = new RoleMap();
    permissionTemplates = new TreeMap<>();
  }

  /**
   * Creates a new {@link RoleBasedAuthorizationStrategy}.
   *
   * @param grantedRoles the roles in the strategy
   */
  public RoleBasedAuthorizationStrategy(Map<String, RoleMap> grantedRoles) {
    this(grantedRoles, null);
  }

  /**
   * Creates a new {@link RoleBasedAuthorizationStrategy}.
   *
   * @param grantedRoles the roles in the strategy
   * @param permissionTemplates the permission templates in the strategy
   */
  public RoleBasedAuthorizationStrategy(Map<String, RoleMap> grantedRoles, @CheckForNull Set<PermissionTemplate> permissionTemplates) {

    this.permissionTemplates = new TreeMap<>();
    if (permissionTemplates != null) {
      for (PermissionTemplate template : permissionTemplates) {
        this.permissionTemplates.put(template.getName(), template);
      }
    }

    RoleMap map = grantedRoles.get(SLAVE);
    agentRoles = map == null ? new RoleMap() : map;

    map = grantedRoles.get(GLOBAL);
    globalRoles = map == null ? new RoleMap() : map;

    map = grantedRoles.get(PROJECT);
    itemRoles = map == null ? new RoleMap() : map;
    refreshPermissionsFromTemplate();
  }

  public static final PermissionGroup GROUP =
          new PermissionGroup(RoleBasedAuthorizationStrategy.class, Messages._RoleBasedAuthorizationStrategy_PermissionGroupTitle());

  public static final Permission ITEM_ROLES_ADMIN = new Permission(
          GROUP,
          "ItemRoles",
          Messages._RoleBasedAuthorizationStrategy_ItemRolesAdminPermissionDescription(),
          Jenkins.ADMINISTER,
          USE_ITEM_AND_AGENT_ROLES,
          new PermissionScope[]{PermissionScope.JENKINS});

  public static final Permission AGENT_ROLES_ADMIN = new Permission(
          GROUP,
          "AgentRoles",
          Messages._RoleBasedAuthorizationStrategy_AgentRolesAdminPermissionDescription(),
          Jenkins.ADMINISTER,
          USE_ITEM_AND_AGENT_ROLES,
          new PermissionScope[]{PermissionScope.JENKINS});

  @Restricted(NoExternalUse.class) // called by jelly
  public static final Permission[] SYSTEM_READ_AND_ITEM_ROLES_ADMIN =
          new Permission[] { Jenkins.SYSTEM_READ, ITEM_ROLES_ADMIN };

  @SuppressFBWarnings(value = "MS_PKGPROTECT", justification = "Used by jelly pages")
  @Restricted(NoExternalUse.class) // called by jelly
  public static final Permission[] SYSTEM_READ_AND_SOME_ROLES_ADMIN =
          new Permission[] { Jenkins.SYSTEM_READ, ITEM_ROLES_ADMIN, AGENT_ROLES_ADMIN };

  /**
   * Upper bound on the number of sids a single {@link #doGetSidsInfo(String)} request may resolve.
   * Each entry can require up to two synchronous security realm lookups, so this keeps a single
   * request from tying up Jenkins request threads or an external realm.
   */
  @Restricted(NoExternalUse.class)
  static final int MAX_SIDS_PER_REQUEST = 150;

  @SuppressFBWarnings(value = "MS_PKGPROTECT", justification = "Used by jelly pages")
  @Restricted(NoExternalUse.class) // called by jelly
  public static final Permission[] ADMINISTER_AND_SOME_ROLES_ADMIN =
          new Permission[] { Jenkins.ADMINISTER, ITEM_ROLES_ADMIN, AGENT_ROLES_ADMIN };

  /**
   * Refresh item permissions from templates.
   */
  private void refreshPermissionsFromTemplate() {
    SortedMap<Role, Set<PermissionEntry>> roles = getGrantedRolesEntries(RoleBasedAuthorizationStrategy.PROJECT);
    for (Role role : roles.keySet()) {
      if (Util.fixEmptyAndTrim(role.getTemplateName()) != null) {
        role.refreshPermissionsFromTemplate(permissionTemplates.get(role.getTemplateName()));
      }
    }
  }

  /**
   * Whether users with {@code Job/Configure} on a folder can manage the item roles scoped to that folder and the folders
   * inside it.
   *
   * @return {@code true} if folder role management is enabled
   */
  public boolean isFolderRoleManagement() {
    return folderRoleManagement;
  }

  /**
   * Enables or disables managing roles from folders, see {@link #isFolderRoleManagement()}.
   *
   * @param folderRoleManagement {@code true} to enable
   */
  @DataBoundSetter
  public void setFolderRoleManagement(boolean folderRoleManagement) {
    this.folderRoleManagement = folderRoleManagement;
  }

  /**
   * Get the root ACL.
   *
   * @return The global ACL
   */
  @Override
  @NonNull
  public SidACL getRootACL() {
    // The ACL asks globalRoles on every check, so one instance serves for the life of the strategy.
    SidACL acl = rootAcl;
    if (acl == null) {
      acl = globalRoles.getACL(RoleType.Global, null);
      rootAcl = acl;
    }
    return acl;
  }

  /**
   * Get the {@link RoleMap} corresponding to the {@link RoleType}.
   *
   * @param roleType the type of the role
   * @return the {@link RoleMap} corresponding to the {@code roleType}
   * @throws IllegalArgumentException for an invalid {@code roleType}
   */
  @NonNull
  @Restricted(NoExternalUse.class)
  public RoleMap getRoleMap(RoleType roleType) {
    switch (roleType) {
      case Global:
        return globalRoles;
      case Project:
        return itemRoles;
      case Slave:
        return agentRoles;
      default:
        throw new IllegalArgumentException("Unknown RoleType: " + roleType);
    }
  }

  /**
   * Get the specific ACL for projects.
   *
   * @param project The access-controlled project
   * @return The project specific ACL
   */
  @Override
  @NonNull
  public ACL getACL(@NonNull Job<?, ?> project) {
    return getACL((AbstractItem) project);
  }

  @Override
  @NonNull
  public ACL getACL(@NonNull AbstractItem project) {
    return itemRoles.getItemAcl(RoleType.Project, project, project.getFullName(), getRootACL());
  }

  @Override
  @NonNull
  public ACL getACL(@NonNull Computer computer) {
    return agentRoles.getItemAcl(RoleType.Slave, computer, computer.getName(), getRootACL());
  }

  @Override
  @NonNull
  public ACL getACL(@NonNull Node node) {
    return agentRoles.getItemAcl(RoleType.Slave, node, node.getNodeName(), getRootACL());
  }

  /**
   * Used by the container realm.
   *
   * @return All the sids referenced by the strategy
   */
  @Override
  @NonNull
  public Collection<String> getGroups() {
    Set<String> sids = new HashSet<>();

    sids.addAll(filterRoleSids(globalRoles));
    sids.addAll(filterRoleSids(itemRoles));
    sids.addAll(filterRoleSids(agentRoles));
    return sids;
  }

  private Set<String> filterRoleSids(RoleMap roleMap) {
    return roleMap.getSidEntries(false).stream().filter(entry -> entry.getType() != AuthorizationType.USER)
        .map(PermissionEntry::getSid).collect(Collectors.toSet());
  }

  /**
   * Get the roles from the global {@link RoleMap}.
   * <p>The returned sorted map is unmodifiable.
   * </p>
   *
   * @param type The object type controlled by the {@link RoleMap}
   * @return All roles from the global {@link RoleMap}.
   * @deprecated Use {@link RoleBasedAuthorizationStrategy#getGrantedRolesEntries(RoleType)}
   */
  @Nullable
  @Deprecated
  public SortedMap<Role, Set<String>> getGrantedRoles(String type) {
    return getRoleMap(RoleType.fromString(type)).getGrantedRoles();
  }

  /**
   * Get the {@link Role}s and the sids assigned to them for the given {@link RoleType}.
   *
   * @param type the type of the role
   * @return roles mapped to the set of user sids assigned to that role
   * @since 2.12
   * @deprecated use {@link #getGrantedRolesEntries(RoleType)}
   */
  @Deprecated
  public SortedMap<Role, Set<String>> getGrantedRoles(@NonNull RoleType type) {
    return getRoleMap(type).getGrantedRoles();
  }

  /**
   * Get the permission templates.
   *
   * @return set of permission templates.
   */
  public Set<PermissionTemplate> getPermissionTemplates() {
    return Set.copyOf(permissionTemplates.values());
  }

  @CheckForNull
  public PermissionTemplate getPermissionTemplate(String templateName) {
    return permissionTemplates.get(templateName);
  }

  public boolean hasPermissionTemplate(String name) {
    return permissionTemplates.containsKey(name);
  }

  /**
   * Get the {@link Role}s and the sids assigned to them for the given {@link RoleType}.
   *
   * @param type the type of the role
   * @return roles mapped to the set of user sids assigned to that role
   */
  public SortedMap<Role, Set<PermissionEntry>> getGrantedRolesEntries(@NonNull String type) {
    return getGrantedRolesEntries(RoleType.fromString(type));
  }

  /**
   * Get the {@link Role}s and the sids assigned to them for the given {@link RoleType}.
   *
   * @param type the type of the role
   * @return roles mapped to the set of user sids assigned to that role
   */
  public SortedMap<Role, Set<PermissionEntry>> getGrantedRolesEntries(@NonNull RoleType type) {
    return getRoleMap(type).getGrantedRolesEntries();
  }


  /**
   * Get all the SIDs referenced by specified {@link RoleMap} type.
   *
   * @param type The object type controlled by the {@link RoleMap}
   * @return All SIDs from the specified {@link RoleMap}.
   */
  public Set<PermissionEntry> getSidEntries(String type) {
    return getRoleMap(RoleType.fromString(type)).getSidEntries();
  }


  /**
   * Get all the SIDs referenced by specified {@link RoleMap} type.
   *
   * @param type The object type controlled by the {@link RoleMap}
   * @return All SIDs from the specified {@link RoleMap}.
   * @deprecated use {@link #getSidEntries(String)}
   */
  @Deprecated
  @CheckForNull
  @SuppressWarnings("checkstyle:AbbreviationAsWordInName")
  public Set<String> getSIDs(String type) {
    return getRoleMap(RoleType.fromString(type)).getSids();
  }

  /**
   * Returns a map associating a {@link RoleType} with each {@link RoleMap}.
   * <p>
   * This method is intended to be used for XML serialization purposes (take a look at the {@link ConverterImpl}) and, as
   * such, must remain private since it exposes all the security config.
   * </p>
   * <p>
   * Iterates in {@link RoleType} declaration order, so config.xml is written the same way on every save.
   * </p>
   */
  @NonNull
  private Map<RoleType, RoleMap> getRoleMaps() {
    Map<RoleType, RoleMap> roleMaps = new EnumMap<>(RoleType.class);
    roleMaps.put(RoleType.Global, globalRoles);
    roleMaps.put(RoleType.Slave, agentRoles);
    roleMaps.put(RoleType.Project, itemRoles);
    return Collections.unmodifiableMap(roleMaps);
  }

  /**
   * Add the given {@link Role} to the {@link RoleMap} associated to the provided class.
   *
   * @param roleType The type of the {@link Role} to be added
   * @param role     The {@link Role} to add
   */
  private void addRole(RoleType roleType, Role role) {
    getRoleMap(roleType).addRole(role);
  }

  /**
   * Assign a role to a sid.
   *
   * @param type The type of role
   * @param role The role to assign
   * @param sid  The sid to assign to
   */
  private void assignRole(RoleType type, Role role, PermissionEntry sid) {
    RoleMap roleMap = getRoleMap(type);
    if (roleMap.hasRole(role)) {
      roleMap.assignRole(role, sid);
    }
  }

  static void persistChanges() throws IOException {
    Jenkins j = instance();
    j.save();
    AuthorizationStrategy as = j.getAuthorizationStrategy();
    if (as instanceof RoleBasedAuthorizationStrategy) {
      RoleBasedAuthorizationStrategy rbas = (RoleBasedAuthorizationStrategy) as;
      rbas.validateConfig();
    }
  }

  private static Jenkins instance() {
    return Jenkins.get();
  }

  private static void checkAdminPerm() {
    instance().checkPermission(Jenkins.ADMINISTER);
  }

  private static void checkPerms(@NonNull Permission... permission) {
    instance().checkAnyPermission(permission);
  }

  private static boolean hasPermissionByRoleTypeForUpdates(String roleTypeAsString) {
    switch (roleTypeAsString) {
      case RoleBasedAuthorizationStrategy.GLOBAL:
        return instance().hasPermission(Jenkins.ADMINISTER);
      case RoleBasedAuthorizationStrategy.PROJECT:
        return instance().hasAnyPermission(ITEM_ROLES_ADMIN);
      case RoleBasedAuthorizationStrategy.SLAVE:
        return instance().hasAnyPermission(AGENT_ROLES_ADMIN);
      default:
        throw new IllegalArgumentException("Unknown RoleType: " + roleTypeAsString);
    }
  }



  private static void checkPermByRoleTypeForUpdates(@NonNull String roleType) {
    switch (roleType) {
      case RoleBasedAuthorizationStrategy.GLOBAL:
        checkAdminPerm();
        break;
      case RoleBasedAuthorizationStrategy.PROJECT:
        checkPerms(ITEM_ROLES_ADMIN);
        break;
      case RoleBasedAuthorizationStrategy.SLAVE:
        checkPerms(AGENT_ROLES_ADMIN);
        break;
      default:
        throw new IllegalArgumentException("Unknown RoleType: " + roleType);
    }
  }

  private static void checkPermByRoleTypeForReading(@NonNull String roleType) {
    switch (roleType) {
      case RoleBasedAuthorizationStrategy.GLOBAL:
        checkPerms(Jenkins.SYSTEM_READ);
        break;
      case RoleBasedAuthorizationStrategy.PROJECT:
        checkPerms(Jenkins.SYSTEM_READ, ITEM_ROLES_ADMIN);
        break;
      case RoleBasedAuthorizationStrategy.SLAVE:
        checkPerms(Jenkins.SYSTEM_READ, AGENT_ROLES_ADMIN);
        break;
      default:
        throw new IllegalArgumentException("Unknown RoleType: " + roleType);
    }
  }

  /**
   * API method to add a permission template.
   *
   * An existing template with the same will only be replaced when overwrite is set. Otherwise, the request will fail with status
   * <code>400</code>
   *
   * @param name The template nae
   * @param permissionIds Comma separated list of permission IDs
   * @param overwrite If an existing template should be overwritten
   */
  @POST
  @Restricted(NoExternalUse.class)
  public void doAddTemplate(@QueryParameter(required = true) String name,
                            @QueryParameter(required = true) String permissionIds,
                            @QueryParameter(required = false) boolean overwrite)
          throws IOException {
    checkPermByRoleTypeForUpdates(PROJECT);
    List<String> permissionList = Arrays.asList(permissionIds.split(","));
    Set<Permission> permissionSet = PermissionHelper.fromStrings(permissionList, true);
    PermissionTemplate template = new PermissionTemplate(permissionSet, name);
    if (!overwrite && hasPermissionTemplate(name)) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST, "A template with name " + name + " already exists.");
      return;
    }
    permissionTemplates.put(name, template);
    refreshPermissionsFromTemplate();
    persistChanges();
  }

  /**
   * API method to remove templates.
   *
   * <p>
   * Example: {@code curl -X POST localhost:8080/role-strategy/strategy/removeTemplates --data "templates=developer,qualits"}
   *
   * @param names  comma separated list of templates to remove
   * @param force  If templates that are in use should be removed
   * @throws IOException in case saving changes fails
   */
  @POST
  @Restricted(NoExternalUse.class)
  public void doRemoveTemplates(@QueryParameter(required = true) String names,
                                @QueryParameter(required = false) boolean force) throws IOException {
    checkPermByRoleTypeForUpdates(PROJECT);
    String[] split = names.split(",");
    for (String templateName : split) {
      templateName = templateName.trim();
      PermissionTemplate pt = getPermissionTemplate(templateName);
      if (pt != null && (!pt.isUsed() || force)) {
        permissionTemplates.remove(templateName);
        RoleMap roleMap = getRoleMap(RoleType.Project);
        for (Role role : roleMap.getRoles()) {
          if (templateName.equals(role.getTemplateName())) {
            role.setTemplateName(null);
          }
        }
      }
    }
    persistChanges();
  }

  /**
   * API method to add a role.
   *
   * <p>Unknown and dangerous permissions are ignored.
   *
   * When specifying a <code>template</code> for an item role, the given permissions are ignored. The named template must exist,
   * otherwise the request fails with status <code>400</code>.
   * The <code>template</code> is ignored when adding global or agent roles.
   *
   * <p>Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/addRole --data "type=globalRoles&amp;roleName=ADM&amp;
   * permissionIds=hudson.model.Item.Discover,hudson.model.Item.ExtendedRead&amp;overwrite=true"}
   *
   *
   * @param type          (globalRoles, projectRoles, slaveRoles)
   * @param roleName      Name of role
   * @param permissionIds Comma separated list of IDs for given roleName
   * @param overwrite     Overwrite existing role
   * @param pattern       Role pattern
   * @param template      Name of template
   * @throws IOException In case saving changes fails
   * @since 2.5.0
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAddRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String permissionIds,
      @QueryParameter(required = true) String overwrite,
      @QueryParameter(required = false) String pattern,
      @QueryParameter(required = false) String template) throws IOException {
    checkPermByRoleTypeForUpdates(type);

    final boolean overwriteb = Boolean.parseBoolean(overwrite);
    String pttrn = ".*";
    String templateName = Util.fixEmptyAndTrim(template);

    if (!type.equals(RoleBasedAuthorizationStrategy.GLOBAL) && pattern != null) {
      pttrn = pattern;
    }
    List<String> permissionList = Arrays.asList(permissionIds.split(","));
    Set<Permission> permissionSet = PermissionHelper.fromStrings(permissionList, true);

    Pattern compiledPattern = compilePatternOrSendError(pttrn);
    if (compiledPattern == null) {
      return;
    }
    saveRole(type, new Role(roleName, compiledPattern, permissionSet, null), templateName, overwriteb);
  }

  /**
   * API method to add an item role scoped to folders rather than to a pattern.
   *
   * <p>The role applies to each listed folder and to everything nested in it, compared by whole path segments, so
   * {@code Team/Special} covers {@code Team/Special/build} but not {@code Team/Special-old}. Folders that do not
   * exist yet are accepted.
   *
   * <p>Like {@link #doAddRole}, the given permissions are ignored when a <code>template</code> is named, and an
   * overwritten role keeps its assignments.
   *
   * <p>Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/addFolderRole --data "roleName=special-builders&
   * permissionIds=hudson.model.Item.Build&overwrite=true&folders=Team/Special"}
   *
   * @param roleName      Name of role
   * @param permissionIds Comma separated list of IDs for given roleName
   * @param overwrite     Overwrite existing role
   * @param folders       Full names of the folders, separated by line breaks (item names can contain commas)
   * @param template      Name of template
   * @throws IOException In case saving changes fails
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAddFolderRole(@QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String permissionIds,
      @QueryParameter(required = true) String overwrite,
      @QueryParameter(required = true) String folders,
      @QueryParameter(required = false) String template) throws IOException {
    checkPermByRoleTypeForUpdates(PROJECT);
    Set<Permission> permissionSet = PermissionHelper.fromStrings(Arrays.asList(permissionIds.split(",")), true);
    Role role;
    try {
      role = Role.forFolders(roleName, Arrays.asList(folders.split(NAME_SEPARATOR)), permissionSet, null, null);
    } catch (IllegalArgumentException e) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST, "At least one folder is required.");
      return;
    }
    saveRole(PROJECT, role, Util.fixEmptyAndTrim(template), Boolean.parseBoolean(overwrite));
  }

  /**
   * API method to add an agent role scoped to a list of agents rather than to a pattern.
   *
   * <p>The role applies to each listed agent, compared by exact name. Agents that do not exist yet are accepted. Like
   * {@link #doAddRole}, an overwritten role keeps its assignments.
   *
   * <p>Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/addAgentScopedRole --data "roleName=linux-builders&
   * permissionIds=hudson.model.Computer.Build&overwrite=true&agents=linux-1%0Alinux-2"}
   *
   * @param roleName      Name of role
   * @param permissionIds Comma separated list of IDs for given roleName
   * @param overwrite     Overwrite existing role
   * @param agents        Names of the agents, separated by line breaks
   * @throws IOException In case saving changes fails
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAddAgentScopedRole(@QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String permissionIds,
      @QueryParameter(required = true) String overwrite,
      @QueryParameter(required = true) String agents) throws IOException {
    checkPermByRoleTypeForUpdates(SLAVE);
    Set<Permission> permissionSet = PermissionHelper.fromStrings(Arrays.asList(permissionIds.split(",")), true);
    Role role;
    try {
      role = Role.forAgents(roleName, Arrays.asList(agents.split(NAME_SEPARATOR)), permissionSet, null);
    } catch (IllegalArgumentException e) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST, "At least one agent is required.");
      return;
    }
    saveRole(SLAVE, role, null, Boolean.parseBoolean(overwrite));
  }

  private void saveRole(String type, Role role, @CheckForNull String templateName, boolean overwrite) throws IOException {
    String roleName = role.getName();
    if (RoleBasedAuthorizationStrategy.PROJECT.equals(type) && templateName != null) {
      if (!hasPermissionTemplate(templateName)) {
        Stapler.getCurrentResponse2().sendError(
                HttpServletResponse.SC_BAD_REQUEST, "A template with name " + templateName + " doesn't exists."
        );
        return;
      }
      role.setTemplateName(templateName);
      role.refreshPermissionsFromTemplate(getPermissionTemplate(templateName));
    }

    RoleType roleType = RoleType.fromString(type);
    RoleMap roleMap = getRoleMap(roleType);
    Role existing = overwrite ? roleMap.getRole(roleName) : null;
    if (existing != null) {
      // Keep the assignments of the role being replaced; dropping them would
      // turn every edit into an implicit unassign-all.
      Set<PermissionEntry> sids = roleMap.getSidEntriesForRole(roleName);
      roleMap.removeRole(existing);
      roleMap.addRole(role, sids != null ? sids : Collections.emptySet());
    } else {
      roleMap.addRole(role);
    }
    persistChanges();
  }

  /**
   * Compile the given pattern, answering the request with a 400 and returning {@code null} when it is not a valid
   * regular expression.
   */
  @CheckForNull
  private static Pattern compilePatternOrSendError(String pattern) throws IOException {
    try {
      return Pattern.compile(pattern);
    } catch (PatternSyntaxException pse) {
      Stapler.getCurrentResponse2().sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid pattern: " + pse.getMessage());
      return null;
    }
  }

  /**
   * API method to remove roles.
   *
   * <p>
   * Example: {@code curl -X POST localhost:8080/role-strategy/strategy/removeRoles --data "type=globalRoles&amp;
   * roleNames=ADM,DEV"}
   *
   * @param type      (globalRoles, projectRoles, slaveRoles)
   * @param roleNames comma separated list of roles to remove from type
   * @throws IOException in case saving changes fails
   * @since 2.5.0
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doRemoveRoles(@QueryParameter(required = true) String type, @QueryParameter(required = true) String roleNames)
      throws IOException {
    checkPermByRoleTypeForUpdates(type);

    RoleMap roleMap = getRoleMap(RoleType.fromString(type));
    String[] split = roleNames.split(",");
    for (String roleName : split) {
      Role role = roleMap.getRole(roleName);
      if (role != null) {
        roleMap.removeRole(role);
      }
    }
    persistChanges();
  }

  /**
   * API method to assign a SID of type EITHER to role.
   *
   * This method should no longer be used to create new entries. The Assign Roles UI still calls it
   * to edit existing ambiguous entries in place until they are migrated to a user or group entry.
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/assignRole --data "type=globalRoles&amp;roleName=ADM
   * &amp;sid=username"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName name of role (single, no list)
   * @param sid      user ID (single, no list)
   * @throws IOException in case saving changes fails
   * @since 2.5.0
   * @deprecated Use {@link #doAssignUserRole} or {@link #doAssignGroupRole} to create unambiguous entries
   */
  @Deprecated
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAssignRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String sid) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    final RoleType roleType = RoleType.fromString(type);
    Role role = getRoleMap(roleType).getRole(roleName);
    if (role != null) {
      assignRole(roleType, role, new PermissionEntry(AuthorizationType.EITHER, sid));
    }
    persistChanges();
  }

  /**
   * API method to assign a User to role.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/assignUserRole --data "type=globalRoles&amp;roleName=ADM
   * &amp;user=username"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName name of role (single, no list)
   * @param user     user ID (single, no list)
   * @throws IOException in case saving changes fails
   * @since TODO
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAssignUserRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String user) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    final RoleType roleType = RoleType.fromString(type);
    Role role = getRoleMap(roleType).getRole(roleName);
    if (role != null) {
      assignRole(roleType, role, new PermissionEntry(AuthorizationType.USER, user));
    }
    persistChanges();
  }

  /**
   * API method to assign a Group to role.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/assignGroupRole --data "type=globalRoles&amp;roleName=ADM
   * &amp;group=groupname"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName name of role (single, no list)
   * @param group    group ID (single, no list)
   * @throws IOException in case saving changes fails
   * @since TODO
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doAssignGroupRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String group) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    final RoleType roleType = RoleType.fromString(type);
    Role role = getRoleMap(roleType).getRole(roleName);
    if (role != null) {
      assignRole(roleType, role, new PermissionEntry(AuthorizationType.GROUP, group));
    }
    persistChanges();
  }

  /**
   * API method to delete a SID from all granted roles.
   * Only SIDS of type EITHER with the given name will be deleted.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/deleteSid --data "type=globalRoles&amp;sid=username"}
   *
   * @param type (globalRoles, projectRoles, slaveRoles)
   * @param sid  user/group ID to remove
   * @throws IOException in case saving changes fails
   * @since 2.4.1
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doDeleteSid(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String sid) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    getRoleMap(RoleType.fromString(type)).deleteSids(new PermissionEntry(AuthorizationType.EITHER, sid));
    persistChanges();
  }

  /**
   * API method to delete a user from all granted roles.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/deleteUser --data "type=globalRoles&amp;user=username"}
   *
   * @param type (globalRoles, projectRoles, slaveRoles)
   * @param user user ID to remove
   * @throws IOException in case saving changes fails
   * @since 2.4.1
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doDeleteUser(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String user) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    getRoleMap(RoleType.fromString(type)).deleteSids(new PermissionEntry(AuthorizationType.USER, user));
    persistChanges();
  }

  /**
   * API method to delete a group from all granted roles.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/deleteGroup --data "type=globalRoles&amp;group=groupname"}
   *
   * @param type  (globalRoles, projectRoles, slaveRoles)
   * @param group group ID to remove
   * @throws IOException in case saving changes fails
   * @since 2.4.1
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doDeleteGroup(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String group) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    getRoleMap(RoleType.fromString(type)).deleteSids(new PermissionEntry(AuthorizationType.GROUP, group));
    persistChanges();
  }

  /**
   * API method to remove a SID from a role.
   * Only entries of type EITHER will be removed. The Assign Roles UI still calls this to edit
   * existing ambiguous entries in place until they are migrated to a user or group entry.
   *
   * use {@link #doUnassignUserRole(String, String, String)} or {@link #doUnassignGroupRole(String, String, String)} to unassign a
   * User or a Group.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/unassignRole --data "type=globalRoles&amp;roleName=AMD&amp;sid=username"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName unassign role with sid
   * @param sid      user ID to remove
   * @throws IOException in case saving changes fails
   *
   * @since 2.6.0
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doUnassignRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String sid) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    RoleMap roleMap = getRoleMap(RoleType.fromString(type));
    Role role = roleMap.getRole(roleName);
    if (role != null) {
      roleMap.deleteRoleSid(new PermissionEntry(AuthorizationType.EITHER, sid), role.getName());
    }
    persistChanges();
  }

  /**
   * API method to remove a user from a role.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/unassignUserRole --data
   *   "type=globalRoles&amp;roleName=AMD&amp;user=username"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName unassign role with sid
   * @param user     user ID to remove
   * @throws IOException in case saving changes fails
   * @since TODO
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doUnassignUserRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String user) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    RoleMap roleMap = getRoleMap(RoleType.fromString(type));
    Role role = roleMap.getRole(roleName);
    if (role != null) {
      roleMap.deleteRoleSid(new PermissionEntry(AuthorizationType.USER, user), role.getName());
    }
    persistChanges();
  }

  /**
   * API method to remove a user from a role.
   *
   * <p>
   * Example:
   * {@code curl -X POST localhost:8080/role-strategy/strategy/unassignGroupRole --data
   *   "type=globalRoles&amp;roleName=AMD&amp;user=username"}
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName unassign role with sid
   * @param group    user ID to remove
   * @throws IOException in case saving changes fails
   * @since TODO
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doUnassignGroupRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName,
      @QueryParameter(required = true) String group) throws IOException {
    checkPermByRoleTypeForUpdates(type);
    RoleMap roleMap = getRoleMap(RoleType.fromString(type));
    Role role = roleMap.getRole(roleName);
    if (role != null) {
      roleMap.deleteRoleSid(new PermissionEntry(AuthorizationType.GROUP, group), role.getName());
    }
    persistChanges();
  }

  /**
   * API method to get the granted permissions of a template and if the template is used.
   *
   * <p>
   * Example: {@code curl -XGET 'http://localhost:8080/jenkins/role-strategy/strategy/getTemplate?name=developer'}
   *
   * <p>
   * Returns json with granted permissions and assigned sids.<br>
   * Example:
   *
   * <pre>{@code
   *   {
   *     "permissionIds": {
   *         "hudson.model.Item.Read":true,
   *         "hudson.model.Item.Build":true,
   *         "hudson.model.Item.Cancel":true,
   *      },
   *      "isUsed": true
   *   }
   * }
   * </pre>
   *
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetTemplate(@QueryParameter(required = true) String name) throws IOException {
    checkPermByRoleTypeForReading(PROJECT);
    JSONObject responseJson = new JSONObject();

    PermissionTemplate template = permissionTemplates.get(name);
    if (template != null) {
      Set<Permission> permissions = template.getPermissions();
      Map<String, Boolean> permissionsMap = new HashMap<>();
      for (Permission permission : permissions) {
        permissionsMap.put(permission.getId(), permission.getEnabled());
      }
      responseJson.put("permissionIds", permissionsMap);
      responseJson.put("isUsed", template.isUsed());
    }
    Stapler.getCurrentResponse2().setContentType("application/json;charset=UTF-8");
    Writer writer = Stapler.getCurrentResponse2().getWriter();
    responseJson.write(writer);
    writer.close();

  }

  /**
   * API method to get the granted permissions of a role and the SIDs assigned to it.
   *
   * <p>
   * Example: {@code curl -XGET 'http://localhost:8080/jenkins/role-strategy/strategy/getRole
   * ?type=projectRoles&roleName=admin'}
   *
   * <p>
   * Returns json with granted permissions and assigned sids.<br>
   * Example:
   *
   * <pre>{@code
   *   {
   *     "permissionIds": {
   *         "hudson.model.Item.Read":true,
   *         "hudson.model.Item.Build":true,
   *         "hudson.model.Item.Cancel":true,
   *      },
   *      "sids": [{"type":"USER","sid":"user1"}, {"type":"USER","sid":"user2"}]
   *      "pattern": ".*",
   *      "template": "developers",
   *   }
   * }
   * </pre>
   *
   *
   * @param type     (globalRoles, projectRoles, slaveRoles)
   * @param roleName name of role (single, no list)
   * @throws IOException In case write response failed
   * @since 2.8.3
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetRole(@QueryParameter(required = true) String type,
      @QueryParameter(required = true) String roleName) throws IOException {
    checkPermByRoleTypeForReading(type);
    JSONObject responseJson = new JSONObject();
    RoleMap roleMap = getRoleMap(RoleType.fromString(type));
    Role role = roleMap.getRole(roleName);
    if (role != null) {
      Set<Permission> permissions = role.getPermissions();
      Map<String, Boolean> permissionsMap = new HashMap<>();
      for (Permission permission : permissions) {
        permissionsMap.put(permission.getId(), permission.getEnabled());
      }
      responseJson.put("permissionIds", permissionsMap);
      if (!type.equals(RoleBasedAuthorizationStrategy.GLOBAL)) {
        responseJson.put("pattern", role.getPattern().pattern());
      }
      if (role.isFolderScoped()) {
        responseJson.put("folders", JSONArray.fromObject(role.getFolders()));
      }
      if (role.isAgentScoped()) {
        responseJson.put("agents", JSONArray.fromObject(role.getAgents()));
      }
      Map<Role, Set<PermissionEntry>> grantedRoleMap = roleMap.getGrantedRolesEntries();
      responseJson.put("sids", grantedRoleMap.get(role));
      if (type.equals(RoleBasedAuthorizationStrategy.PROJECT)) {
        responseJson.put("template", role.getTemplateName());
      }
    }

    Stapler.getCurrentResponse2().setContentType("application/json;charset=UTF-8");
    Writer writer = Stapler.getCurrentResponse2().getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * API method to get all roles and the SIDs assigned to the roles for a roletype.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getAllRoles?type=projectRoles}
   *
   * <p>
   * Returns a json with roles and sids<br>
   * Example:
   *
   * <pre>{@code
   *   {
   *     "role2": [{"type":"USER","sid":"user1"}, {"type":"USER","sid":"user2"}],
   *     "role2": [{"type":"GROUP","sid":"group1"}, {"type":"USER","sid":"user2"}]
   *   }
   * }</pre>
   *
   * @param type (globalRoles by default, projectRoles, slaveRoles)
   *
   * @since 2.6.0
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetAllRoles(@QueryParameter(fixEmpty = true) String type) throws IOException {
    if (type == null) {
      type = RoleType.Global.getStringType();
    }
    checkPermByRoleTypeForReading(type);
    RoleMap roleMap = getRoleMap(RoleType.fromString(type));

    JSONObject responseJson = new JSONObject();
    for (Map.Entry<Role, Set<PermissionEntry>> grantedRole : roleMap.getGrantedRolesEntries().entrySet()) {
      responseJson.put(grantedRole.getKey().getName(), grantedRole.getValue());
    }

    Stapler.getCurrentResponse2().setContentType("application/json;charset=UTF-8");
    Writer writer = Stapler.getCurrentResponse2().getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * API method to get all SIDs and the assigned roles for a roletype.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getRoleAssignments?type=projectRoles}
   *
   * <p>
   * Returns a json with sids and roles<br>
   * Example:
   *
   * <pre>{@code
   *   [
   *     {
   *       "name": "d032386",
   *       "type": "USER",
   *       "roles": ["admin"]
   *     },
   *     {
   *       "name": "tester",
   *       "type": "USER",
   *       "roles": ["reader", "tester"]
   *     }
   *   ]
   * }</pre>
   *
   * @param type (globalRoles by default, projectRoles, slaveRoles)
   *
   * @since 2.6.0
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetRoleAssignments(@QueryParameter(fixEmpty = true) String type) throws IOException {
    if (type == null) {
      type = RoleType.Global.getStringType();
    }
    checkPermByRoleTypeForReading(type);

    JSONArray responseJson = roleAssignmentsToJson(type);
    Stapler.getCurrentResponse2().setContentType("application/json;charset=UTF-8");
    Writer writer = Stapler.getCurrentResponse2().getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * Serializes all sid entries of a role type with their assigned roles. Shared by
   * {@link #doGetRoleAssignments} and the Assign Roles page bootstrap so the two cannot drift.
   *
   * @param type role type (globalRoles, projectRoles, slaveRoles)
   * @return JSON array of {@code {name, type, roles[]}} objects
   */
  @Restricted(NoExternalUse.class)
  JSONArray roleAssignmentsToJson(String type) {
    Set<PermissionEntry> sidEntries = getRoleMap(RoleType.fromString(type)).getSidEntries(true);
    SortedMap<Role, Set<PermissionEntry>> rolesEntries = getGrantedRolesEntries(type);
    JSONArray responseJson = new JSONArray();
    for (PermissionEntry entry : sidEntries) {
      JSONObject userEntry = new JSONObject();
      userEntry.put("name", entry.getSid());
      userEntry.put("type", entry.getType().toString());
      JSONArray roles = new JSONArray();
      for (Map.Entry<Role, Set<PermissionEntry>> roleEntry : rolesEntries.entrySet()) {
        if (roleEntry.getValue().contains(entry)) {
          roles.add(roleEntry.getKey().getName());
        }
      }
      userEntry.put("roles", roles);
      responseJson.add(userEntry);
    }
    return responseJson;
  }

  /**
   * API method to resolve a batch of sids against the security realm.
   *
   * <p>
   * Example: {@code curl -X POST localhost:8080/role-strategy/strategy/getSidsInfo
   * --data-urlencode 'sids=[{"sid":"alice","type":"USER"}]'}
   *
   * <p>
   * Returns a json array in request order; each item carries a {@code resolution} of
   * {@code found}, {@code not-found}, {@code unknown} (realm cannot decide or the caller lacks
   * Overall/SystemRead) or {@code internal} (the reserved {@code authenticated} and
   * {@code anonymous} sids), plus {@code foundAs} (USER or GROUP) and {@code displayName} when
   * the sid resolved to a name differing from the id.
   *
   * @param sids JSON array of {@code {sid, type}} objects; a form field rather than repeated query
   *             parameters because sids may contain arbitrary characters (e.g. LDAP DNs). Rejected
   *             with {@code 400} when it holds more than {@link #MAX_SIDS_PER_REQUEST} entries.
   * @throws IOException when unable to write the response
   */
  @RequirePOST
  @Restricted(NoExternalUse.class)
  public void doGetSidsInfo(@QueryParameter(required = true) String sids) throws IOException {
    Jenkins jenkins = Jenkins.get();
    jenkins.checkAnyPermission(SYSTEM_READ_AND_SOME_ROLES_ADMIN);

    JSONArray items = JSONArray.fromObject(sids);
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    if (items.size() > MAX_SIDS_PER_REQUEST) {
      // Reject oversized batches up front, before any realm lookup begins: an EITHER entry can
      // cost two lookups each, and an unbounded array could otherwise tie up Jenkins request
      // threads or an external realm.
      response.sendError(HttpServletResponse.SC_BAD_REQUEST,
          "Too many sids requested at once (" + items.size() + " > " + MAX_SIDS_PER_REQUEST + ")");
      return;
    }

    // Role-type admins without SystemRead may manage assignments but must not probe the realm,
    // mirroring the reading gate the legacy checkName endpoint applied.
    SecurityRealm realm = jenkins.hasPermission(Jenkins.SYSTEM_READ) ? jenkins.getSecurityRealm() : null;

    JSONArray responseJson = new JSONArray();
    for (Object item : items) {
      JSONObject request = (JSONObject) item;
      responseJson.add(sidInfoToJson(request.getString("sid"), AuthorizationType.valueOf(request.getString("type")), realm));
    }
    response.setContentType("application/json;charset=UTF-8");
    Writer writer = response.getWriter();
    responseJson.write(writer);
    writer.close();
  }

  static JSONObject sidInfoToJson(String sid, AuthorizationType type, @CheckForNull SecurityRealm realm) {
    JSONObject json = new JSONObject();
    json.put("sid", sid);
    json.put("type", type.toString());
    if (realm == null) {
      json.put("resolution", "unknown");
      return json;
    }
    if ("authenticated".equals(sid) && type != AuthorizationType.USER) {
      json.put("resolution", "internal");
      json.put("foundAs", AuthorizationType.GROUP.toString());
      return json;
    }
    if ("anonymous".equals(sid) && type != AuthorizationType.GROUP) {
      json.put("resolution", "internal");
      json.put("foundAs", AuthorizationType.USER.toString());
      return json;
    }
    try {
      ValidationUtil.SidResolution userResolution = null;
      ValidationUtil.SidResolution groupResolution = null;
      switch (type) {
        case USER:
          userResolution = ValidationUtil.resolveUser(sid, realm);
          break;
        case GROUP:
          groupResolution = ValidationUtil.resolveGroup(sid, realm);
          break;
        case EITHER:
        default:
          userResolution = ValidationUtil.resolveUser(sid, realm);
          if (userResolution.getKind() != ValidationUtil.SidResolutionKind.FOUND) {
            groupResolution = ValidationUtil.resolveGroup(sid, realm);
          }
          break;
      }
      if (userResolution != null && userResolution.getKind() == ValidationUtil.SidResolutionKind.FOUND) {
        json.put("resolution", "found");
        json.put("foundAs", AuthorizationType.USER.toString());
        putDisplayName(json, userResolution);
      } else if (groupResolution != null && groupResolution.getKind() == ValidationUtil.SidResolutionKind.FOUND) {
        json.put("resolution", "found");
        json.put("foundAs", AuthorizationType.GROUP.toString());
        putDisplayName(json, groupResolution);
      } else if (isUnknown(userResolution) || isUnknown(groupResolution)) {
        json.put("resolution", "unknown");
      } else {
        json.put("resolution", "not-found");
      }
    } catch (RuntimeException e) {
      // one misbehaving sid must not fail the whole batch
      json.put("resolution", "unknown");
    }
    return json;
  }

  private static boolean isUnknown(@CheckForNull ValidationUtil.SidResolution resolution) {
    return resolution != null && resolution.getKind() == ValidationUtil.SidResolutionKind.UNKNOWN;
  }

  private static void putDisplayName(JSONObject json, ValidationUtil.SidResolution resolution) {
    if (resolution.getDisplayName() != null) {
      json.put("displayName", resolution.getDisplayName());
    }
  }

  /**
   * API method to get a list of items matching a pattern.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getMatchingJobs?pattern=^staging.*}
   *
   * @param pattern Pattern to match against
   * @param maxJobs Maximum matching items to search for
   * @throws IOException when unable to write response
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetMatchingJobs(@QueryParameter(required = true) String pattern,
      @QueryParameter() int maxJobs) throws IOException {
    checkPerms(ITEM_ROLES_ADMIN);
    Pattern compiledPattern = compilePatternOrSendError(pattern);
    if (compiledPattern == null) {
      return;
    }
    List<String> matchingItems = new ArrayList<>();
    int itemCount = RoleMap.getMatchingItemNames(matchingItems, compiledPattern, maxJobs);
    JSONObject responseJson = new JSONObject();
    responseJson.put("matchingJobs", matchingItems);
    responseJson.put("itemCount", itemCount);
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    response.setContentType("application/json;charset=UTF-8");
    Writer writer = response.getWriter();
    responseJson.write(writer);
    writer.close();
  }

  private static final int DEFAULT_MAX_NAMES = 20;

  /**
   * Separates folders or agents in a submitted list. Only CR and LF count: {@code \R} also splits on U+2028 and
   * U+2029, which can be part of an item name.
   */
  static final String NAME_SEPARATOR = "\\r\\n|[\\r\\n]";

  /**
   * API method to list folders, for choosing the scope of a folder-scoped item role.
   *
   * <p>
   * Lists the full names of items that contain other items (folders, multibranch projects, organization folders)
   * whose full name contains {@code query}, ignoring case.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getFolders?query=team&max=20}
   *
   * @param query Text the full name must contain; empty or missing lists all folders
   * @param max   Maximum number of names to return; missing or not positive means 20.
   *              {@code count} in the response is the total number of matches, so callers can tell when the list
   *              was cut short.
   * @throws IOException when unable to write response
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetFolders(@QueryParameter String query, @QueryParameter int max) throws IOException {
    checkPerms(ITEM_ROLES_ADMIN);
    int limit = max > 0 ? max : DEFAULT_MAX_NAMES;
    String needle = Util.fixNull(query).trim().toLowerCase(Locale.ROOT);
    List<String> folders = new ArrayList<>();
    for (Item item : Jenkins.get().allItems(Item.class,
        i -> i instanceof ItemGroup && i.getFullName().toLowerCase(Locale.ROOT).contains(needle))) {
      folders.add(item.getFullName());
    }
    Collections.sort(folders);
    JSONObject responseJson = new JSONObject();
    responseJson.put("folders", folders.subList(0, Math.min(limit, folders.size())));
    responseJson.put("count", folders.size());
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    response.setContentType("application/json;charset=UTF-8");
    Writer writer = response.getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * API method to list agents, for choosing the scope of an agent-scoped agent role.
   *
   * <p>
   * Lists the names of agents whose name contains {@code query}, ignoring case. The built-in node has no name to list.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getAgents?query=linux&max=20}
   *
   * @param query Text the name must contain; empty or missing lists all agents
   * @param max   Maximum number of names to return; missing or not positive means 20.
   *              {@code count} in the response is the total number of matches, so callers can tell when the list
   *              was cut short.
   * @throws IOException when unable to write response
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetAgents(@QueryParameter String query, @QueryParameter int max) throws IOException {
    checkPerms(AGENT_ROLES_ADMIN);
    int limit = max > 0 ? max : DEFAULT_MAX_NAMES;
    String needle = Util.fixNull(query).trim().toLowerCase(Locale.ROOT);
    List<String> agents = new ArrayList<>();
    for (Node node : Jenkins.get().getNodes()) {
      String name = node.getNodeName();
      if (name.toLowerCase(Locale.ROOT).contains(needle)) {
        agents.add(name);
      }
    }
    Collections.sort(agents);
    JSONObject responseJson = new JSONObject();
    responseJson.put("agents", agents.subList(0, Math.min(limit, agents.size())));
    responseJson.put("count", agents.size());
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    response.setContentType("application/json;charset=UTF-8");
    Writer writer = response.getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * API method to get a list of agents matching a pattern.
   *
   * <p>
   * Example: {@code curl -X GET localhost:8080/role-strategy/strategy/getMatchingAgents?pattern=^linux.*}
   *
   * @param pattern   Pattern to match against
   * @param maxAgents Maximum matching agents to search for
   * @throws IOException when unable to write response
   */
  @GET
  @Restricted(NoExternalUse.class)
  public void doGetMatchingAgents(@QueryParameter(required = true) String pattern,
      @QueryParameter() int maxAgents) throws IOException {
    checkPerms(AGENT_ROLES_ADMIN);
    Pattern compiledPattern = compilePatternOrSendError(pattern);
    if (compiledPattern == null) {
      return;
    }
    List<String> matchingAgents = new ArrayList<>();
    int agentCount = RoleMap.getMatchingAgentNames(matchingAgents, compiledPattern, maxAgents);
    JSONObject responseJson = new JSONObject();
    responseJson.put("matchingAgents", matchingAgents);
    responseJson.put("agentCount", agentCount);
    StaplerResponse2 response = Stapler.getCurrentResponse2();
    response.setContentType("application/json;charset=UTF-8");
    Writer writer = response.getWriter();
    responseJson.write(writer);
    writer.close();
  }

  /**
   * Checks if there are ambiguous entries and adds them to the monitor.
   */
  @Restricted(NoExternalUse.class)
  public void validateConfig() {
    List<PermissionEntry> sids = new ArrayList<>();
    sids.addAll(getSidEntries(RoleBasedAuthorizationStrategy.GLOBAL));
    sids.addAll(getSidEntries(RoleBasedAuthorizationStrategy.SLAVE));
    sids.addAll(getSidEntries(RoleBasedAuthorizationStrategy.PROJECT));
    AmbiguousSidsAdminMonitor.get().updateEntries(sids);
  }

  /**
   * Validate the config after System config was loaded.
   */
  @Initializer(after = InitMilestone.SYSTEM_CONFIG_LOADED)
  public static void init() {
    Jenkins j = instance();
    AuthorizationStrategy as = j.getAuthorizationStrategy();
    if (as instanceof RoleBasedAuthorizationStrategy) {
      RoleBasedAuthorizationStrategy rbas = (RoleBasedAuthorizationStrategy) as;
      rbas.validateConfig();
    }
  }

  @Extension
  public static final DescriptorImpl DESCRIPTOR = new DescriptorImpl();

  /**
   * Converter used to persist and retrieve the strategy from disk.
   *
   * <p>
   * This converter is there to manually handle the marshalling/unmarshalling of this strategy: Doing so is a little bit
   * dirty but allows to easily update the plugin when new access controlled object (for the moment: Job and Project) will
   * be introduced. If it's the case, there's only the need to update the getRoleMaps() method.
   * </p>
   */
  public static class ConverterImpl implements Converter {
    @Override
    public boolean canConvert(Class type) {
      return type == RoleBasedAuthorizationStrategy.class;
    }

    /**
     * Writes permissions sorted by id, as the live set is unordered and config.xml diffs (e.g. Job Config History)
     * should show only changes.
     */
    private static void writePermissions(HierarchicalStreamWriter writer, Set<Permission> permissions) {
      writer.startNode("permissions");
      permissions.stream().map(Permission::getId).sorted().forEach(id -> {
        writer.startNode("permission");
        writer.setValue(id);
        writer.endNode();
      });
      writer.endNode();
    }

    @Override
    public void marshal(Object source, HierarchicalStreamWriter writer, MarshallingContext context) {
      RoleBasedAuthorizationStrategy strategy = (RoleBasedAuthorizationStrategy) source;

      writer.startNode(PERMISSION_TEMPLATES);
      for (PermissionTemplate permissionTemplate : strategy.permissionTemplates.values()) {
        writer.startNode("template");
        writer.addAttribute("name", permissionTemplate.getName());
        writePermissions(writer, permissionTemplate.getPermissions());
        writer.endNode(); // end template
      }
      writer.endNode(); // end permissionTemplates

      // Role maps
      Map<RoleType, RoleMap> maps = strategy.getRoleMaps();
      for (Map.Entry<RoleType, RoleMap> map : maps.entrySet()) {
        RoleMap roleMap = map.getValue();
        writer.startNode("roleMap");
        writer.addAttribute("type", map.getKey().getStringType());

        for (Map.Entry<Role, Set<PermissionEntry>> grantedRole : roleMap.getGrantedRolesEntries().entrySet()) {
          Role role = grantedRole.getKey();
          if (role != null) {
            writer.startNode("role");
            writer.addAttribute("name", role.getName());
            writer.addAttribute("pattern", role.getPattern().pattern());
            if (Util.fixEmptyAndTrim(role.getTemplateName()) != null) {
              writer.addAttribute("templateName", role.getTemplateName());
            }

            writePermissions(writer, role.getPermissions());

            writer.startNode("assignedSIDs");
            // Sorted, as the live set is unordered and config.xml diffs (e.g. Job Config History) should show only changes
            for (PermissionEntry entry : new TreeSet<>(grantedRole.getValue())) {
              writer.startNode("sid");
              writer.addAttribute("type", entry.getType().toString());
              writer.setValue(entry.getSid());
              writer.endNode();
            }
            writer.endNode();

            // Last child, so older versions that do not know it read permissions and sids first and then skip it,
            // falling back to the equivalent pattern written above.
            SortedSet<String> folders = role.getFolders();
            if (folders != null) {
              writer.startNode("folders");
              for (String folder : folders) {
                writer.startNode("folder");
                writer.setValue(folder);
                writer.endNode();
              }
              writer.endNode();
            }
            SortedSet<String> agents = role.getAgents();
            if (agents != null) {
              writer.startNode("agents");
              for (String agent : agents) {
                writer.startNode("agent");
                writer.setValue(agent);
                writer.endNode();
              }
              writer.endNode();
            }

            writer.endNode();
          }
        }
        writer.endNode();
      }

      // Written only when enabled, so configurations that do not use it stay unchanged.
      if (strategy.folderRoleManagement) {
        writer.startNode(FOLDER_ROLE_MANAGEMENT);
        writer.setValue("true");
        writer.endNode();
      }
    }

    @Override
    public Object unmarshal(HierarchicalStreamReader reader, final UnmarshallingContext context) {
      final Map<String, RoleMap> roleMaps = new HashMap<>();
      final Set<PermissionTemplate> permissionTemplates = new HashSet<>();
      boolean folderRoleManagement = false;
      while (reader.hasMoreChildren()) {
        reader.moveDown();

        if (reader.getNodeName().equals(FOLDER_ROLE_MANAGEMENT)) {
          folderRoleManagement = Boolean.parseBoolean(reader.getValue());
        }

        if (reader.getNodeName().equals(PERMISSION_TEMPLATES)) {
          while (reader.hasMoreChildren()) {
            reader.moveDown();
            Set<Permission> permissions = new HashSet<>();
            String name = reader.getAttribute("name");
            String next = ((ExtendedHierarchicalStreamReader) reader).peekNextChild();
            if (next != null && next.equals("permissions")) {
              reader.moveDown();
              while (reader.hasMoreChildren()) {
                reader.moveDown();
                Permission p = PermissionHelper.resolvePermissionFromString(reader.getValue());
                if (p != null) {
                  permissions.add(p);
                }
                reader.moveUp();
              }
              reader.moveUp();
            }
            permissionTemplates.add(new PermissionTemplate(permissions, name));
            reader.moveUp();
          }
        }

        // roleMaps
        if (reader.getNodeName().equals("roleMap")) {
          String type = reader.getAttribute("type");
          RoleMap map = new RoleMap();
          while (reader.hasMoreChildren()) {
            reader.moveDown();
            String name = reader.getAttribute("name");
            final String pattern = reader.getAttribute("pattern");
            final String templateName = reader.getAttribute("templateName");
            Set<Permission> permissions = new HashSet<>();

            String next = ((ExtendedHierarchicalStreamReader) reader).peekNextChild();
            if (next != null && next.equals("permissions")) {
              reader.moveDown();
              while (reader.hasMoreChildren()) {
                reader.moveDown();
                Permission p = PermissionHelper.resolvePermissionFromString(reader.getValue());
                if (p != null) {
                  permissions.add(p);
                }

                reader.moveUp();
              }
              reader.moveUp();
            }

            List<PermissionEntry> sids = new ArrayList<>();
            next = ((ExtendedHierarchicalStreamReader) reader).peekNextChild();
            if (next != null && next.equals("assignedSIDs")) {
              reader.moveDown();
              while (reader.hasMoreChildren()) {
                reader.moveDown();
                String entryTypeValue = reader.getAttribute("type");
                AuthorizationType authType = AuthorizationType.EITHER;
                String sid = reader.getValue();
                if (entryTypeValue != null) {
                  try {
                    authType = AuthorizationType.valueOf(entryTypeValue);
                  } catch (IllegalArgumentException ex) {
                    LOGGER.log(Level.WARNING, "Unknown AuthorizationType {0} for SID {1} in Role {2}/{3}",
                        new Object[] { entryTypeValue, sid, type, name });
                    throw ex;
                  }
                }
                sids.add(new PermissionEntry(authType, sid));
                reader.moveUp();
              }
              reader.moveUp();
            }

            List<String> folders = null;
            next = ((ExtendedHierarchicalStreamReader) reader).peekNextChild();
            if (next != null && next.equals("folders")) {
              folders = new ArrayList<>();
              reader.moveDown();
              while (reader.hasMoreChildren()) {
                reader.moveDown();
                folders.add(reader.getValue());
                reader.moveUp();
              }
              reader.moveUp();
            }

            List<String> agents = null;
            next = ((ExtendedHierarchicalStreamReader) reader).peekNextChild();
            if (next != null && next.equals("agents")) {
              agents = new ArrayList<>();
              reader.moveDown();
              while (reader.hasMoreChildren()) {
                reader.moveDown();
                agents.add(reader.getValue());
                reader.moveUp();
              }
              reader.moveUp();
            }

            // Only item roles can be folder-scoped and only agent roles agent-scoped; anything else, or an empty list,
            // keeps the stored pattern.
            SortedSet<String> folderSet = PROJECT.equals(type) ? Role.normalizeFolders(folders) : Collections.emptySortedSet();
            SortedSet<String> agentSet = SLAVE.equals(type) ? Role.normalizeAgents(agents) : Collections.emptySortedSet();
            Role role;
            if (!folderSet.isEmpty()) {
              role = Role.forFolders(name, folderSet, permissions, "", templateName);
            } else if (!agentSet.isEmpty()) {
              role = Role.forAgents(name, agentSet, permissions, "");
            } else {
              role = new Role(name, Pattern.compile(pattern), permissions, "", templateName);
            }
            map.addRole(role);
            for (PermissionEntry pe : sids) {
              map.assignRole(role, pe);
            }
            reader.moveUp();
          }
          roleMaps.put(type, map);
        }

        reader.moveUp();
      }

      RoleBasedAuthorizationStrategy strategy = new RoleBasedAuthorizationStrategy(roleMaps, permissionTemplates);
      strategy.folderRoleManagement = folderRoleManagement;
      return strategy;
    }

    protected RoleBasedAuthorizationStrategy create() {
      return new RoleBasedAuthorizationStrategy();
    }
  }

  /**
   * Retrieves instance of the strategy.
   *
   * @return Strategy instance or {@code null} if it is disabled.
   */
  @CheckForNull
  public static RoleBasedAuthorizationStrategy getInstance() {
    final Jenkins jenkins = Jenkins.getInstanceOrNull();
    final AuthorizationStrategy authStrategy = jenkins != null ? jenkins.getAuthorizationStrategy() : null;
    if (authStrategy instanceof RoleBasedAuthorizationStrategy) {
      return (RoleBasedAuthorizationStrategy) authStrategy;
    }

    // Nothing to do here, not a Role strategy
    return null;
  }

  /**
   * Control job create using {@link org.jenkinsci.plugins.rolestrategy.RoleBasedProjectNamingStrategy}.
   *
   * @since 2.2.0
   * @deprecated Always available since 1.566
   */
  @Deprecated
  public static boolean isCreateAllowed() {
    return true;
  }

  /**
   * Descriptor used to bind the strategy to the Web forms.
   */
  public static final class DescriptorImpl extends Descriptor<AuthorizationStrategy> {

    @Override
    @NonNull
    public String getDisplayName() {
      return Messages.RoleBasedAuthorizationStrategy_DisplayName();
    }

    /**
     * Checks if the value contains whitespace at begin or end.
     *
     * @param value Value to check
     * @return FormValidation
     */
    @RequirePOST
    public FormValidation doCheckForWhitespace(@QueryParameter String value) {
      checkPerms(ITEM_ROLES_ADMIN, AGENT_ROLES_ADMIN);
      if (value == null || value.trim().equals(value)) {
        return FormValidation.ok();
      } else {
        return FormValidation.warning(Messages.RoleBasedProjectNamingStrategy_WhiteSpaceWillBeTrimmed());
      }
    }

    /**
     * Called on role generator form submission.
     */
    @RequirePOST
    @Restricted(NoExternalUse.class)
    public void doTemplatesSubmit(StaplerRequest2 req, StaplerResponse2 rsp) throws ServletException, IOException {
      checkPermByRoleTypeForUpdates(PROJECT);
      req.setCharacterEncoding("UTF-8");
      JSONObject json = req.getSubmittedForm();
      AuthorizationStrategy oldStrategy = instance().getAuthorizationStrategy();
      if (json.has(PERMISSION_TEMPLATES) && oldStrategy instanceof RoleBasedAuthorizationStrategy) {
        RoleBasedAuthorizationStrategy strategy = (RoleBasedAuthorizationStrategy) oldStrategy;

        JSONObject permissionTemplatesJson = json.getJSONObject(PERMISSION_TEMPLATES);
        Map<String, PermissionTemplate> permissionTemplates = new TreeMap<>();
        for (Map.Entry<String, JSONObject> r : (Set<Map.Entry<String, JSONObject>>)
            permissionTemplatesJson.getJSONObject("data").entrySet()) {
          String templateName = r.getKey();
          Set<String> permissionStrings = new HashSet<>();
          for (Map.Entry<String, Boolean> e : (Set<Map.Entry<String, Boolean>>) r.getValue().entrySet()) {
            if (e.getValue()) {
              permissionStrings.add(e.getKey());
            }
          }
          PermissionTemplate permissionTemplate = new PermissionTemplate(templateName, permissionStrings);
          permissionTemplates.put(templateName, permissionTemplate);
        }

        strategy.permissionTemplates = permissionTemplates;
        strategy.refreshPermissionsFromTemplate();
        persistChanges();
      }
    }

    /**
     * Method called on Jenkins Manage panel submission, and plugin specific forms to create the
     * {@link AuthorizationStrategy} object.
     */
    @Override
    public AuthorizationStrategy newInstance(StaplerRequest2 req, JSONObject formData) {
      AuthorizationStrategy oldStrategy = instance().getAuthorizationStrategy();
      RoleBasedAuthorizationStrategy strategy;

      // If the form contains data, it means the method has been called by plugin
      // specifics forms, and we need to handle it.
      if ((formData.has(GLOBAL) || formData.has(PROJECT) || formData.has(SLAVE)) && oldStrategy instanceof RoleBasedAuthorizationStrategy) {
        strategy = new RoleBasedAuthorizationStrategy();
        readRoles(formData, RoleType.Global, strategy, (RoleBasedAuthorizationStrategy) oldStrategy);
        readRoles(formData, RoleType.Project, strategy, (RoleBasedAuthorizationStrategy) oldStrategy);
        readRoles(formData, RoleType.Slave, strategy, (RoleBasedAuthorizationStrategy) oldStrategy);
        strategy.permissionTemplates = ((RoleBasedAuthorizationStrategy) oldStrategy).permissionTemplates;
      } else if (oldStrategy instanceof RoleBasedAuthorizationStrategy) {
        // When called from Hudson Manage panel, but was already on a role-based
        // strategy
        // Do nothing, keep the same strategy
        strategy = (RoleBasedAuthorizationStrategy) oldStrategy;
      } else {
        // When called from Hudson Manage panel, but when the previous strategy wasn't
        // role-based, it means we need to create an admin role, and assign it to the
        // current user to not throw him out of the webapp
        strategy = new RoleBasedAuthorizationStrategy();
        Role adminRole = createAdminRole();
        strategy.addRole(RoleType.Global, adminRole);
        strategy.assignRole(RoleType.Global, adminRole, new PermissionEntry(AuthorizationType.USER, getCurrentUser()));
      }
      if (formData.has(FOLDER_ROLE_MANAGEMENT)) {
        // Configure Global Security, the only form with this field.
        strategy.setFolderRoleManagement(formData.getBoolean(FOLDER_ROLE_MANAGEMENT));
      } else if (oldStrategy instanceof RoleBasedAuthorizationStrategy rbas) {
        strategy.setFolderRoleManagement(rbas.isFolderRoleManagement());
      }

      return strategy;
    }

    private void copyRolesFromOldStrategy(final RoleType roleType, RoleBasedAuthorizationStrategy targetStrategy,
        RoleBasedAuthorizationStrategy oldStrategy) {
      RoleMap roleMap = oldStrategy.getRoleMap(roleType);
      for (Role role : roleMap.getRoles()) {
        targetStrategy.addRole(roleType, role);
        Set<PermissionEntry> sids = roleMap.getSidEntriesForRole(role.getName());
        if (sids != null) {
          for (PermissionEntry sid : sids) {
            targetStrategy.assignRole(roleType, role, sid);
          }
        }
      }
    }

    private void readRoles(JSONObject formData, final RoleType roleType, RoleBasedAuthorizationStrategy targetStrategy,
        RoleBasedAuthorizationStrategy oldStrategy) {
      final String roleTypeAsString = roleType.getStringType();
      // if no permission, take the roles from the oldStrategy
      if (!hasPermissionByRoleTypeForUpdates(roleTypeAsString)) {
        LOGGER.fine("Not enough permissions to save roles for " + roleTypeAsString + ". Copying roles from old strategy.");
        copyRolesFromOldStrategy(roleType, targetStrategy, oldStrategy);
        return;
      }
      // Check if there's data for the role type in the form
      if (!formData.has(roleTypeAsString)) {
        LOGGER.log(Level.INFO, "Form data does not contain " + roleTypeAsString + ". Copying roles from old strategy.");
        copyRolesFromOldStrategy(roleType, targetStrategy, oldStrategy);
        return;
      }
      JSONObject roles = formData.getJSONObject(roleTypeAsString);
      if (!roles.containsKey("data")) {
        assert false : "No data at role description";
        return;
      }
      LOGGER.fine("Saving roles for " + roleTypeAsString);
      // Continue processing the roles
      RoleMap roleMap = oldStrategy.getRoleMap(roleType);

      for (Map.Entry<String, JSONObject> r : (Set<Map.Entry<String, JSONObject>>) roles.getJSONObject("data").entrySet()) {
        String pattern = ".*";
        if (r.getValue().has("pattern")) {
          pattern = r.getValue().getString("pattern");
          r.getValue().remove("pattern");
        }
        if (pattern == null) {
          pattern = ".*";
        }
        String templateName = null;
        if (r.getValue().has("templateName")) {
          templateName = r.getValue().getString("templateName");
          r.getValue().remove("templateName");
        }
        SortedSet<String> folders = Collections.emptySortedSet();
        if (r.getValue().has("folders")) {
          if (roleType == RoleType.Project) {
            Object raw = r.getValue().get("folders");
            Collection<String> rawFolders = raw instanceof JSONArray
                ? ((JSONArray) raw).stream().map(String::valueOf).collect(Collectors.toList())
                : Arrays.asList(String.valueOf(raw).split(NAME_SEPARATOR));
            folders = Role.normalizeFolders(rawFolders);
            if (folders.isEmpty()) {
              // Falling back to the pattern here would grant the role on every item.
              throw new Failure("Role '" + r.getKey() + "': folders must contain at least one folder");
            }
          }
          r.getValue().remove("folders");
        }
        SortedSet<String> agents = Collections.emptySortedSet();
        if (r.getValue().has("agents")) {
          if (roleType == RoleType.Slave) {
            Object raw = r.getValue().get("agents");
            Collection<String> rawAgents = raw instanceof JSONArray
                ? ((JSONArray) raw).stream().map(String::valueOf).collect(Collectors.toList())
                : Arrays.asList(String.valueOf(raw).split(NAME_SEPARATOR));
            agents = Role.normalizeAgents(rawAgents);
            if (agents.isEmpty()) {
              // Falling back to the pattern here would grant the role on every agent.
              throw new Failure("Role '" + r.getKey() + "': agents must contain at least one agent");
            }
          }
          r.getValue().remove("agents");
        }
        Set<Permission> permissions = new HashSet<>();
        for (Map.Entry<String, Boolean> e : (Set<Map.Entry<String, Boolean>>) r.getValue().entrySet()) {
          if (e.getValue()) {
            Permission p = Permission.fromId(e.getKey());
            permissions.add(p);
          }
        }
        String roleName = r.getKey();
        Role role;
        if (!folders.isEmpty()) {
          role = Role.forFolders(roleName, folders, permissions, "", templateName);
        } else if (!agents.isEmpty()) {
          role = Role.forAgents(roleName, agents, permissions, "");
        } else {
          role = new Role(roleName, Pattern.compile(pattern), permissions, "", templateName);
        }
        targetStrategy.addRole(roleType, role);

        Set<PermissionEntry> sids = roleMap.getSidEntriesForRole(roleName);
        if (sids != null) {
          for (PermissionEntry sid : sids) {
            targetStrategy.assignRole(roleType, role, sid);
          }
        }
      }
    }

    /**
     * Create an admin role.
     */
    private Role createAdminRole() {
      Set<Permission> permissions = new HashSet<>();
      permissions.add(Jenkins.ADMINISTER);
      return new Role("admin", permissions);
    }

    /**
     * Get the current user ({@code Anonymous} if not logged-in).
     *
     * @return Sid of the current user
     */
    private String getCurrentUser() {
      PrincipalSid currentUser = new PrincipalSid(Jenkins.getAuthentication2());
      return currentUser.getPrincipal();
    }

    /**
     * Get the needed permissions groups.
     *
     * @param type Role type
     * @return Groups, which should be displayed for a specific role type. {@code null} if an unsupported type is defined.
     */
    @Nullable
    public List<PermissionGroup> getGroups(@NonNull String type) {
      List<PermissionGroup> groups = new ArrayList<>();
      PermissionScope permissionScope;
      switch (type) {
        case GLOBAL:
          permissionScope = PermissionScope.JENKINS;
          break;
        case PROJECT:
          permissionScope = PermissionScope.ITEM_GROUP;
          break;
        case SLAVE:
          permissionScope = PermissionScope.COMPUTER;
          break;
        default:
          return groups;
      }
      for (PermissionGroup group : PermissionGroup.getAll()) {
        if (group == PermissionGroup.get(Permission.class)) {
          continue;
        }
        if (!group.hasPermissionContainedBy(permissionScope)) {
          continue;
        }
        for (Permission p : group.getPermissions()) {
          if (p.getEnabled()) {
            groups.add(group);
            break;
          }
        }
      }
      return groups;
    }

    /**
     * Used from Jelly.
     *
     * @param type Role type
     * @param p    Permission
     * @return true if permission should be shown
     */
    @Restricted(NoExternalUse.class)
    public boolean showPermission(String type, Permission p) {
      switch (type) {
        case GLOBAL:
          if (PermissionHelper.isDangerous(p)) {
            return false;
          }
          return p.getEnabled();
        case PROJECT:
          if (!p.isContainedBy(PermissionScope.ITEM_GROUP)) {
            return false;
          }
          return p.getEnabled();
        case SLAVE:
          if (!p.isContainedBy(PermissionScope.COMPUTER)) {
            return false;
          }
          return p.getEnabled();
        default:
          return false;
      }
    }

    /**
     * Returns a String with the permissions that imply the given permission.
     *
     * @param p Permission
     * @return String with implying permission
     */
    @Restricted(DoNotUse.class)
    public String impliedByList(Permission p) {
      List<Permission> impliedBys = new ArrayList<>();
      while (p.impliedBy != null) {
        p = p.impliedBy;
        impliedBys.add(p);
      }
      return StringUtils.join(impliedBys.stream().map(Permission::getId).collect(Collectors.toList()), " ");
    }

    /**
     * Validate the pattern.
     *
     * @param value Pattern to validate
     * @return FormValidation object with result
     */
    @RequirePOST
    @Restricted(NoExternalUse.class)
    public FormValidation doCheckPattern(@QueryParameter String value) {
      try {
        Pattern.compile(value);
      } catch (PatternSyntaxException pse) {
        return FormValidation.error(pse.getMessage());
      }
      return FormValidation.ok();
    }

    /**
     * Whether the Assign Roles dialog can autocomplete users and groups for the current user.
     *
     * @return true when a {@link io.jenkins.plugins.authcommons.PrincipalSearchProvider} can search the configured security realm and the
     *     current user may look sids up in it
     */
    @Restricted(NoExternalUse.class)
    public boolean isPrincipalSearchAvailable() {
      Jenkins jenkins = Jenkins.get();
      return jenkins.hasAnyPermission(ADMINISTER_AND_SOME_ROLES_ADMIN)
          && jenkins.hasPermission(Jenkins.SYSTEM_READ)
          && PrincipalSearch.isAvailable();
    }

    /**
     * Searches the security realm for users and groups to assign roles to.
     *
     * <p>Like {@link #doCheckSidName(String, String)}, the realm is only consulted for users with
     * {@link Jenkins#SYSTEM_READ}.
     *
     * @param q the text to search for
     * @param type USER, GROUP, or empty for both
     * @param limit maximum number of results
     * @return JSON of the form {@code {"results": [{"sid", "type", "displayName", "description"}]}}
     */
    @GET
    @Restricted(NoExternalUse.class)
    public HttpResponse doSearchPrincipals(@QueryParameter String q, @QueryParameter String type,
        @QueryParameter Integer limit) {
      Jenkins jenkins = Jenkins.get();
      jenkins.checkAnyPermission(ADMINISTER_AND_SOME_ROLES_ADMIN);
      jenkins.checkPermission(Jenkins.SYSTEM_READ);
      return PrincipalSearch.searchResponse(q, type, limit);
    }

    /**
     * Looks a sid up in the security realm and returns an html snippet, with icon and resolved
     * display name, that the Assign Roles dialog shows below the name field.
     *
     * <p>Missing sids render struck through but still validate OK: an assignment for a sid the
     * realm cannot resolve (e.g. a group from an external directory) is legal.
     *
     * @param value the sid to look up
     * @param type  USER or GROUP
     * @return FormValidation whose message is the html snippet
     */
    @RequirePOST
    @Restricted(NoExternalUse.class)
    public FormValidation doCheckSidName(@QueryParameter String value, @QueryParameter String type) {
      String sid = Util.fixEmptyAndTrim(value);
      if (sid == null) {
        return FormValidation.ok();
      }
      String escapedSid = Functions.escape(sid);

      if (!Jenkins.get().hasPermission(Jenkins.SYSTEM_READ)) {
        return FormValidation.ok(escapedSid); // can't check
      }

      final AuthorizationType authType;
      try {
        authType = AuthorizationType.valueOf(type);
      } catch (RuntimeException e) {
        return FormValidation.error("Invalid type: " + type);
      }
      if (authType == AuthorizationType.EITHER) {
        // ambiguous entries cannot be created from the dialog
        return FormValidation.error("Invalid type: " + type);
      }
      boolean isGroup = authType == AuthorizationType.GROUP;

      if ("authenticated".equals(sid) && isGroup) {
        return FormValidation.respond(FormValidation.Kind.OK,
            ValidationUtil.formatUserGroupValidationResponse(authType, escapedSid, "Internal group"));
      }
      if ("anonymous".equals(sid) && !isGroup) {
        return FormValidation.respond(FormValidation.Kind.OK,
            ValidationUtil.formatUserGroupValidationResponse(authType, escapedSid, "Internal user"));
      }

      SecurityRealm realm = Jenkins.get().getSecurityRealm();
      ValidationUtil.SidResolution resolution;
      try {
        resolution = isGroup ? ValidationUtil.resolveGroup(sid, realm) : ValidationUtil.resolveUser(sid, realm);
      } catch (RuntimeException e) {
        // A realm may throw for lookups it does not support (e.g. UnsupportedOperationException);
        // treat that the same as an inconclusive lookup instead of failing the request.
        return FormValidation.ok(escapedSid);
      }
      String kindWord = isGroup ? "Group" : "User";
      switch (resolution.getKind()) {
        case FOUND:
          String displayName = resolution.getDisplayName();
          if (displayName == null) {
            return FormValidation.respond(FormValidation.Kind.OK,
                ValidationUtil.formatUserGroupValidationResponse(authType, escapedSid, kindWord));
          }
          return FormValidation.respond(FormValidation.Kind.OK,
              ValidationUtil.formatUserGroupValidationResponse(authType, Util.escape(displayName),
                  kindWord + " " + escapedSid));
        case NOT_FOUND:
          return FormValidation.respond(FormValidation.Kind.OK,
              ValidationUtil.formatNonExistentUserGroupValidationResponse(authType, escapedSid,
                  kindWord + " not found"));
        default:
          // the realm cannot decide, so show the plain sid without a verdict
          return FormValidation.ok(escapedSid);
      }
    }

  }
}
