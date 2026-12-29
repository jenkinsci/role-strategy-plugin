package org.jenkinsci.plugins.rolestrategy;

import com.michelin.cio.hudson.plugins.rolestrategy.Messages;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.View;
import hudson.util.FormValidation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
import org.kohsuke.stapler.StaplerRequest2;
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

  private final List<String> names;

  /**
   * Constructor.
   *
   * @param names the names of the roles
   */
  @DataBoundConstructor
  public RolesViewAudience(@CheckForNull List<String> names) {
    this.names = normalize(names == null ? Stream.empty() : names.stream());
  }

  /**
   * The names of the roles, trimmed, without blank or repeated ones, in the order given.
   */
  @NonNull
  public List<String> getNames() {
    return Collections.unmodifiableList(names);
  }

  private static List<String> normalize(Stream<String> names) {
    // An ArrayList, which XStream writes as a plain list
    return new ArrayList<>(names.filter(Objects::nonNull).map(String::trim).filter(name -> !name.isEmpty())
        .collect(Collectors.toCollection(LinkedHashSet::new)));
  }

  /**
   * The names as the form field holds them, one per line, as they can contain commas and spaces.
   */
  @NonNull
  public String getRoles() {
    return String.join("\n", names);
  }

  /**
   * The chosen roles, for the role search.
   */
  @NonNull
  public String getRolesJson() {
    JSONArray array = new JSONArray();
    names.forEach(role -> array.add(toJson(role)));
    return array.toString();
  }

  private static JSONObject toJson(String role) {
    return new JSONObject().element("sid", role).element("type", "ROLE").element("displayName", role);
  }

  private static List<String> parse(@CheckForNull String roles) {
    return normalize(Util.fixNull(roles).lines());
  }

  @Override
  public boolean includes(@NonNull Authentication authentication) {
    RoleBasedAuthorizationStrategy strategy = RoleBasedAuthorizationStrategy.getInstance();
    if (strategy == null || names.isEmpty()) {
      return false;
    }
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
     * Binds the form, whose field holds one role name per line.
     */
    @Override
    public RolesViewAudience newInstance(StaplerRequest2 req, @NonNull JSONObject formData) {
      return new RolesViewAudience(parse(formData.optString("roles")));
    }

    /**
     * Searches for global and item roles by name, for those who can configure the view. Only finds the roles they can see.
     */
    @GET
    public HttpResponse doSearchRoles(@AncestorInPath View view, @QueryParameter String q) {
      checkCanChoose(view);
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

    /**
     * Whether the current user can see all the roles that can be chosen, so the search can find any of them.
     */
    @Restricted(NoExternalUse.class)
    public boolean canSeeAllRoles() {
      return ROLE_TYPES.stream().allMatch(DescriptorImpl::canSee);
    }

    private static Collection<Role> visibleRoles(RoleType type) {
      RoleBasedAuthorizationStrategy strategy = RoleBasedAuthorizationStrategy.getInstance();
      return strategy != null && canSee(type) ? strategy.getRoleMap(type).getRoles() : List.of();
    }

    /**
     * Checks that the roles exist, as far as the user can see the roles, and warns when there are none, which is allowed,
     * as Configuration as Code can set it.
     */
    @POST
    public FormValidation doCheckRoles(@AncestorInPath View view, @QueryParameter String value) {
      checkCanChoose(view);
      if (RoleBasedAuthorizationStrategy.getInstance() == null) {
        return FormValidation.warning(Messages.RolesViewAudience_NotEnabled());
      }
      List<String> roles = parse(value);
      if (roles.isEmpty()) {
        return FormValidation.warning(Messages.RolesViewAudience_NoRoleChosen());
      }
      Set<String> missing = new LinkedHashSet<>(roles);
      ROLE_TYPES.stream().flatMap(type -> visibleRoles(type).stream()).map(Role::getName).forEach(missing::remove);
      if (missing.isEmpty()) {
        return FormValidation.ok();
      }
      String list = String.join(", ", missing);
      return FormValidation.warning(canSeeAllRoles() ? Messages.RolesViewAudience_UnknownRoles(list)
          : Messages.RolesViewAudience_CannotCheckRoles(list));
    }
  }
}
