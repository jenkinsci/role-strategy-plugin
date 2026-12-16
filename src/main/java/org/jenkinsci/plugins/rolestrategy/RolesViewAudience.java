package org.jenkinsci.plugins.rolestrategy;

import com.michelin.cio.hudson.plugins.rolestrategy.Messages;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.model.dashboard.ViewAudience;
import jenkins.model.dashboard.ViewAudienceDescriptor;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;
import org.springframework.security.core.Authentication;

/**
 * Pins a view to the dashboard by default for the users that are assigned any of some global or item roles.
 */
@Restricted(NoExternalUse.class)
public class RolesViewAudience extends ViewAudience {

  /** Where the roles are looked up. Agent roles are left out, as they say nothing about the items a user works on. */
  private static final List<RoleType> ROLE_TYPES = List.of(RoleType.Global, RoleType.Project);

  private final String roles;

  /**
   * Constructor.
   *
   * @param roles the names of the roles, one per line, as they can contain commas and spaces
   */
  @DataBoundConstructor
  public RolesViewAudience(String roles) {
    this.roles = Util.fixNull(roles);
  }

  @NonNull
  public String getRoles() {
    return roles;
  }

  private static Set<String> parse(String roles) {
    return roles.lines().map(String::trim).filter(role -> !role.isEmpty()).collect(Collectors.toSet());
  }

  @Override
  public boolean includes(@NonNull Authentication authentication) {
    RoleBasedAuthorizationStrategy strategy = RoleBasedAuthorizationStrategy.getInstance();
    if (strategy == null) {
      return false;
    }
    Set<String> names = parse(roles);
    return ROLE_TYPES.stream().anyMatch(type -> strategy.getRoleMap(type).isAnyRoleAssigned(names, authentication));
  }

  /**
   * The descriptor.
   */
  @Extension
  @Symbol("roles")
  public static class DescriptorImpl extends ViewAudienceDescriptor {

    @NonNull
    @Override
    public String getDisplayName() {
      return Messages.RolesViewAudience_DisplayName();
    }

    /**
     * Checks that roles are given and, for users who can see the roles, that they exist.
     */
    @POST
    public FormValidation doCheckRoles(@QueryParameter String value) {
      Set<String> names = parse(Util.fixNull(value));
      if (names.isEmpty()) {
        return FormValidation.error(Messages.RolesViewAudience_NoRoles());
      }
      RoleBasedAuthorizationStrategy strategy = RoleBasedAuthorizationStrategy.getInstance();
      if (strategy == null) {
        return FormValidation.warning(Messages.RolesViewAudience_NotEnabled());
      }
      if (!Jenkins.get().hasPermission(Jenkins.SYSTEM_READ)) {
        return FormValidation.ok();
      }
      Set<String> existing = ROLE_TYPES.stream().flatMap(type -> strategy.getRoleMap(type).getRoles().stream())
          .map(Role::getName).collect(Collectors.toSet());
      String missing = names.stream().filter(name -> !existing.contains(name)).sorted().collect(Collectors.joining(", "));
      return missing.isEmpty() ? FormValidation.ok() : FormValidation.warning(Messages.RolesViewAudience_UnknownRoles(missing));
    }
  }
}
