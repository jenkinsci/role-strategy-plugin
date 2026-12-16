package org.jenkinsci.plugins.rolestrategy;

import com.michelin.cio.hudson.plugins.rolestrategy.Messages;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.View;
import hudson.util.FormValidation;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.model.dashboard.ViewAudience;
import jenkins.model.dashboard.ViewAudienceDescriptor;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.json.JsonHttpResponse;
import org.kohsuke.stapler.verb.GET;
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

  /**
   * The chosen roles, for the role search.
   */
  @NonNull
  public String getRolesJson() {
    JSONArray array = new JSONArray();
    parse(roles).forEach(role -> array.add(toJson(role)));
    return array.toString();
  }

  private static JSONObject toJson(String role) {
    return new JSONObject().element("sid", role).element("type", "ROLE").element("displayName", role);
  }

  private static Set<String> parse(String roles) {
    return roles.lines().map(String::trim).filter(role -> !role.isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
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

    private static final int MAX_RESULTS = 50;

    @NonNull
    @Override
    public String getDisplayName() {
      return Messages.RolesViewAudience_DisplayName();
    }

    /**
     * Searches for global and item roles by name, for those who can configure the view. Only finds the roles they can see.
     */
    @GET
    public HttpResponse doSearchRoles(@AncestorInPath View view, @QueryParameter String q) {
      if (view == null) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
      } else {
        view.checkPermission(View.CONFIGURE);
      }
      String query = Util.fixNull(q).trim().toLowerCase(Locale.ROOT);
      Map<String, JSONObject> results = new TreeMap<>(String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder()));
      for (RoleType type : ROLE_TYPES) {
        String label = type == RoleType.Global ? Messages.RolesViewAudience_GlobalRole() : Messages.RolesViewAudience_ItemRole();
        for (Role role : visibleRoles(type)) {
          if (role.getName().toLowerCase(Locale.ROOT).contains(query)) {
            // The same name matches either type, so it is listed once, with both
            results.merge(role.getName(), toJson(role.getName()).element("description", label), (first, second) ->
                first.element("description", first.getString("description") + ", " + second.getString("description")));
          }
        }
      }
      JSONArray array = new JSONArray();
      results.values().stream().limit(MAX_RESULTS).forEach(array::add);
      return new JsonHttpResponse(new JSONObject().element("results", array), 200);
    }

    private static boolean canSee(RoleType type) {
      return type == RoleType.Global ? Jenkins.get().hasPermission(Jenkins.SYSTEM_READ)
          : Jenkins.get().hasAnyPermission(Jenkins.SYSTEM_READ, RoleBasedAuthorizationStrategy.ITEM_ROLES_ADMIN);
    }

    private static Collection<Role> visibleRoles(RoleType type) {
      RoleBasedAuthorizationStrategy strategy = RoleBasedAuthorizationStrategy.getInstance();
      return strategy != null && canSee(type) ? strategy.getRoleMap(type).getRoles() : List.of();
    }

    /**
     * Checks, for users who can see the roles, that they exist.
     */
    @POST
    public FormValidation doCheckRoles(@QueryParameter String value) {
      if (RoleBasedAuthorizationStrategy.getInstance() == null) {
        return FormValidation.warning(Messages.RolesViewAudience_NotEnabled());
      }
      if (!ROLE_TYPES.stream().allMatch(DescriptorImpl::canSee)) {
        return FormValidation.ok();
      }
      Set<String> missing = parse(Util.fixNull(value));
      ROLE_TYPES.stream().flatMap(type -> visibleRoles(type).stream()).map(Role::getName).forEach(missing::remove);
      return missing.isEmpty() ? FormValidation.ok()
          : FormValidation.warning(Messages.RolesViewAudience_UnknownRoles(String.join(", ", missing)));
    }
  }
}
