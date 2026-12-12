package org.jenkinsci.plugins.rolestrategy.casc;

import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionTemplate;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import io.jenkins.plugins.casc.Attribute;
import io.jenkins.plugins.casc.BaseConfigurator;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.Configurator;
import io.jenkins.plugins.casc.ConfiguratorException;
import io.jenkins.plugins.casc.impl.attributes.MultivaluedAttribute;
import io.jenkins.plugins.casc.model.CNode;
import io.jenkins.plugins.casc.model.Mapping;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Provides the configuration logic for Role Strategy plugin.
 *
 * @author Oleg Nenashev
 * @since 2.11
 */
@Extension(optional = true, ordinal = 2)
@Restricted({NoExternalUse.class})
public class RoleBasedAuthorizationStrategyConfigurator extends BaseConfigurator<RoleBasedAuthorizationStrategy> {

  @Override
  @NonNull
  public String getName() {
    return "roleStrategy";
  }

  @Override
  public Class<RoleBasedAuthorizationStrategy> getTarget() {
    return RoleBasedAuthorizationStrategy.class;
  }

  @NonNull
  @Override
  public Class getImplementedAPI() {
    return GrantedRoles.class;
  }

  @Override
  protected RoleBasedAuthorizationStrategy instance(Mapping map, ConfigurationContext context) throws ConfiguratorException {
    final Configurator<GrantedRoles> c = context.lookupOrFail(GrantedRoles.class);
    final GrantedRoles roles = c.configure(map.remove("roles"), context);
    rejectScope(roles.getGlobal(), RoleDefinition::getFolders, "folders", "item", "global");
    rejectScope(roles.getAgents(), RoleDefinition::getFolders, "folders", "item", "agent");
    rejectScope(roles.getGlobal(), RoleDefinition::getAgents, "agents", "agent", "global");
    rejectScope(roles.getItems(), RoleDefinition::getAgents, "agents", "agent", "item");
    validateScope(roles.getItems(), RoleDefinition::getFolders, "folders", "folder");
    validateScope(roles.getAgents(), RoleDefinition::getAgents, "agents", "agent");
    final Set<PermissionTemplate> permissionTemplates = getPermissionTemplates(map, context);

    return new RoleBasedAuthorizationStrategy(roles.toMap(), permissionTemplates);
  }

  private static void rejectScope(@CheckForNull Set<RoleDefinition> definitions,
      Function<RoleDefinition, SortedSet<String>> scope, String attribute, String supportedType, String roleType)
      throws ConfiguratorException {
    if (definitions == null) {
      return;
    }
    for (RoleDefinition definition : definitions) {
      if (scope.apply(definition) != null) {
        throw new ConfiguratorException("Role '" + definition.getName() + "': " + attribute + " are only supported for "
            + supportedType + " roles, not " + roleType + " roles");
      }
    }
  }

  /**
   * A folder or agent list that ends up empty must fail rather than fall back to the default pattern, which would grant
   * the role on every item or agent; giving a pattern as well would leave one of the two silently ignored.
   */
  private static void validateScope(@CheckForNull Set<RoleDefinition> definitions,
      Function<RoleDefinition, SortedSet<String>> scope, String attribute, String entry) throws ConfiguratorException {
    if (definitions == null) {
      return;
    }
    for (RoleDefinition definition : definitions) {
      SortedSet<String> names = scope.apply(definition);
      if (names == null) {
        continue;
      }
      if (names.isEmpty()) {
        throw new ConfiguratorException("Role '" + definition.getName() + "': " + attribute + " must contain at least one "
            + entry);
      }
      if (definition.getPattern() != null) {
        throw new ConfiguratorException("Role '" + definition.getName() + "': set either pattern or " + attribute
            + ", not both");
      }
    }
  }

  private static Set<PermissionTemplate> getPermissionTemplates(Mapping map, ConfigurationContext context) throws ConfiguratorException {
    final Configurator<PermissionTemplateDefinition> c = context.lookupOrFail(PermissionTemplateDefinition.class);
    Set<PermissionTemplate> permissionTemplates = new TreeSet<>();
    CNode sub = map.remove("permissionTemplates");
    if (sub != null) {
      for (CNode o : sub.asSequence()) {
        PermissionTemplateDefinition template = c.configure(o, context);
        permissionTemplates.add(template.getPermissionTemplate());
      }
    }
    return permissionTemplates;
  }

  @Override
  protected void configure(Mapping config, RoleBasedAuthorizationStrategy instance, boolean dryrun,
                           ConfigurationContext context) throws ConfiguratorException {
    super.configure(config, instance, dryrun, context);

    if (!dryrun) {
      instance.validateConfig();
    }
  }

  @Override
  @NonNull
  public Set<Attribute<RoleBasedAuthorizationStrategy, ?>> describe() {
    return new HashSet<>(Arrays.asList(
            new Attribute<RoleBasedAuthorizationStrategy, GrantedRoles>("roles", GrantedRoles.class).getter(target -> {
              SortedSet<RoleDefinition> globalRoles = getRoleDefinitions(target.getGrantedRolesEntries(RoleType.Global));
              SortedSet<RoleDefinition> agentRoles = getRoleDefinitions(target.getGrantedRolesEntries(RoleType.Slave));
              SortedSet<RoleDefinition> projectRoles = getRoleDefinitions(target.getGrantedRolesEntries(RoleType.Project));
              return new GrantedRoles(globalRoles, projectRoles, agentRoles);
            }),
            new MultivaluedAttribute<RoleBasedAuthorizationStrategy, PermissionTemplateDefinition>("permissionTemplates",
                PermissionTemplateDefinition.class).getter(target -> getPermissionTemplateDefinitions(target.getPermissionTemplates())),
            new Attribute<RoleBasedAuthorizationStrategy, Boolean>("folderRoleManagement", Boolean.class)
                .getter(RoleBasedAuthorizationStrategy::isFolderRoleManagement)
                .setter(RoleBasedAuthorizationStrategy::setFolderRoleManagement)
    ));
  }

  @CheckForNull
  @Override
  public CNode describe(RoleBasedAuthorizationStrategy instance, ConfigurationContext context) throws Exception {
    return compare(instance, new RoleBasedAuthorizationStrategy(Collections.emptyMap()), context);
  }

  private Set<PermissionTemplateDefinition> getPermissionTemplateDefinitions(Set<PermissionTemplate> permissionTemplates) {
    if (permissionTemplates == null) {
      return Collections.emptySortedSet();
    }
    return new TreeSet<>(permissionTemplates.stream().map(RoleBasedAuthorizationStrategyConfigurator::getPermissionTemplateDefinition)
            .collect(Collectors.toSet()));
  }

  private static PermissionTemplateDefinition getPermissionTemplateDefinition(PermissionTemplate permissionTemplate) {
    List<String> permissions = permissionTemplate.getPermissions().stream()
            .map(permission -> permission.group.getId() + "/" + permission.name).collect(Collectors.toList());
    return new PermissionTemplateDefinition(permissionTemplate.getName(), permissions);
  }

  private SortedSet<RoleDefinition> getRoleDefinitions(@CheckForNull SortedMap<Role, Set<PermissionEntry>> roleMap) {
    if (roleMap == null) {
      return Collections.emptySortedSet();
    }
    return new TreeSet<>(roleMap.entrySet().stream().map(getRoleDefinition()).collect(Collectors.toSet()));
  }

  private Function<Map.Entry<Role, Set<PermissionEntry>>, RoleDefinition> getRoleDefinition() {
    return roleSetEntry -> {
      Role role = roleSetEntry.getKey();
      List<String> permissions = role.getPermissions().stream()
              .map(permission -> permission.group.title.toString(
                      Locale.US) + "/" + permission.name).collect(Collectors.toList());
      Set<RoleDefinition.RoleDefinitionEntry> roleDefinitionEntries = roleSetEntry.getValue().stream()
              .map(RoleDefinition.RoleDefinitionEntry::fromPermissionEntry)
              .collect(Collectors.toSet());
      final RoleDefinition roleDefinition = new RoleDefinition(role.getName(), role.getDescription(),
              role.isFolderScoped() || role.isAgentScoped() ? null : role.getPattern().pattern(), permissions);
      roleDefinition.setFolders(role.getFolders());
      roleDefinition.setAgents(role.getAgents());
      roleDefinition.setEntries(roleDefinitionEntries);
      roleDefinition.setTemplateName(role.getTemplateName());
      return roleDefinition;
    };
  }
}
