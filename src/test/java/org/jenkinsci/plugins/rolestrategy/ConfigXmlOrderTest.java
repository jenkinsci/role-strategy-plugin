package org.jenkinsci.plugins.rolestrategy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionTemplate;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import hudson.model.Computer;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.View;
import hudson.security.Permission;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The persisted configuration has a stable order, so that diffs of config.xml (for example in the Job Config History
 * plugin) only show what changed.
 */
@WithJenkins
class ConfigXmlOrderTest {

  private static final Pattern ROLE_MAP_TYPE = Pattern.compile("<roleMap type=\"([^\"]+)\"");
  private static final Pattern PERMISSIONS_BLOCK = Pattern.compile("(?s)<permissions>(.*?)</permissions>");
  private static final Pattern PERMISSION = Pattern.compile("<permission>([^<]+)</permission>");
  private static final Pattern SIDS_BLOCK = Pattern.compile("(?s)<assignedSIDs>(.*?)</assignedSIDs>");
  private static final Pattern SID = Pattern.compile("<sid type=\"([^\"]+)\">([^<]+)</sid>");

  private static final List<Permission> UNSORTED_PERMISSIONS = List.of(View.READ, Run.UPDATE, Item.DISCOVER, Item.CONFIGURE,
      View.CONFIGURE, Item.BUILD, Item.WORKSPACE, Run.DELETE, Item.CANCEL, Item.DELETE, Item.READ, Run.ARTIFACTS, Jenkins.READ);

  @Issue("440")
  @Test
  void roleMapsAreWrittenInRoleTypeOrder(JenkinsRule j) {
    String xml = Jenkins.XSTREAM2.toXML(createStrategy());

    assertThat(all(ROLE_MAP_TYPE, xml), contains(RoleBasedAuthorizationStrategy.GLOBAL, RoleBasedAuthorizationStrategy.PROJECT,
        RoleBasedAuthorizationStrategy.SLAVE));
  }

  @Issue("440")
  @Test
  void permissionsAreWrittenSortedById(JenkinsRule j) {
    String xml = Jenkins.XSTREAM2.toXML(createStrategy());

    List<String> permissionBlocks = all(PERMISSIONS_BLOCK, xml);
    assertThat(permissionBlocks, not(empty()));
    for (String block : permissionBlocks) {
      List<String> ids = all(PERMISSION, block);
      assertThat(ids, is(ids.stream().sorted().toList()));
    }
  }

  @Issue("440")
  @Test
  void sidsAreWrittenSortedByTypeAndName(JenkinsRule j) {
    String xml = Jenkins.XSTREAM2.toXML(createStrategy());

    List<String> sidBlocks = all(SIDS_BLOCK, xml);
    assertThat(sidBlocks, not(empty()));
    for (String block : sidBlocks) {
      List<PermissionEntry> entries = new ArrayList<>();
      Matcher m = SID.matcher(block);
      while (m.find()) {
        entries.add(new PermissionEntry(AuthorizationType.valueOf(m.group(1)), m.group(2)));
      }
      assertThat(entries, is(entries.stream().sorted().toList()));
    }
  }

  @Issue("440")
  @Test
  void sortedConfigReadsBackUnchanged(JenkinsRule j) {
    RoleBasedAuthorizationStrategy original = createStrategy();
    String xml = Jenkins.XSTREAM2.toXML(original);

    RoleBasedAuthorizationStrategy reloaded = (RoleBasedAuthorizationStrategy) Jenkins.XSTREAM2.fromXML(xml);

    for (RoleType type : RoleType.values()) {
      assertThat(reloaded.getRoleMap(type).getGrantedRolesEntries(), is(original.getRoleMap(type).getGrantedRolesEntries()));
      for (Role role : original.getRoleMap(type).getRoles()) {
        assertThat(reloaded.getRoleMap(type).getRole(role.getName()).getPermissions(), is(role.getPermissions()));
      }
    }
    assertThat(reloaded.getPermissionTemplate("builders").getPermissions(),
        is(original.getPermissionTemplate("builders").getPermissions()));
    assertThat(Jenkins.XSTREAM2.toXML(reloaded), is(xml));
  }

  private static RoleBasedAuthorizationStrategy createStrategy() {
    Set<Permission> permissions = new LinkedHashSet<>(UNSORTED_PERMISSIONS);

    RoleMap global = roleMap(new Role("readers", Pattern.compile(".*"),
        new LinkedHashSet<>(List.of(View.READ, Jenkins.READ, Computer.CONNECT)), null),
        user("frank"), user("carol"), user("alice"), user("erin"), user("dave"), user("bob"), group("zeta-team"),
        new PermissionEntry(AuthorizationType.EITHER, "legacy"));
    RoleMap project = roleMap(new Role("devs", Pattern.compile("app-.*"), permissions, null),
        group("devops"), group("zeta-team"), group("alpha-team"));
    RoleMap agents = roleMap(new Role("agents", Pattern.compile("agent-.*"),
        new LinkedHashSet<>(List.of(Computer.DISCONNECT, Computer.BUILD, Computer.CONNECT)), null), user("ops"));

    return new RoleBasedAuthorizationStrategy(
        Map.of(RoleBasedAuthorizationStrategy.GLOBAL, global, RoleBasedAuthorizationStrategy.PROJECT, project,
            RoleBasedAuthorizationStrategy.SLAVE, agents),
        Set.of(new PermissionTemplate(permissions, "builders")));
  }

  private static RoleMap roleMap(Role role, PermissionEntry... sids) {
    SortedMap<Role, Set<PermissionEntry>> grantedRoles = new TreeMap<>();
    grantedRoles.put(role, new LinkedHashSet<>(List.of(sids)));
    return new RoleMap(grantedRoles);
  }

  private static PermissionEntry user(String sid) {
    return new PermissionEntry(AuthorizationType.USER, sid);
  }

  private static PermissionEntry group(String sid) {
    return new PermissionEntry(AuthorizationType.GROUP, sid);
  }

  private static List<String> all(Pattern pattern, String text) {
    List<String> result = new ArrayList<>();
    Matcher m = pattern.matcher(text);
    while (m.find()) {
      result.add(m.group(1));
    }
    return result;
  }
}
