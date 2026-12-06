package org.jenkinsci.plugins.rolestrategy;

import static io.jenkins.plugins.casc.misc.Util.getJenkinsRoot;
import static io.jenkins.plugins.casc.misc.Util.toYamlString;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorException;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import org.junit.jupiter.api.Test;

@WithJenkinsConfiguredWithCode
class AgentScopedRolesCascTest {

  @Test
  @ConfiguredWithCode("Configuration-as-Code-Agents.yml")
  void importsAgentScopedAgentRoles(JenkinsConfiguredWithCodeRule j) {
    RoleBasedAuthorizationStrategy rbas = (RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy();
    Role agents = rbas.getRoleMap(RoleType.Slave).getRole("linux-builders");
    assertThat(agents.getAgents(), contains("linux-1", "linux-2"));
    assertFalse(rbas.getRoleMap(RoleType.Slave).getRole("by-pattern").isAgentScoped());
  }

  @Test
  @ConfiguredWithCode("Configuration-as-Code-Agents.yml")
  void exportsAgentsInsteadOfTheDerivedPattern(JenkinsConfiguredWithCodeRule j) throws Exception {
    ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
    CNode strategy = getJenkinsRoot(context).get("authorizationStrategy");
    String exported = toYamlString(strategy);

    assertThat(exported, containsString("agents:\n      - \"linux-1\"\n      - \"linux-2\""));
    assertThat(exported, containsString("pattern: \"win-.*\""));
    assertThat(exported, not(containsString("\\\\Q")));
  }

  private ConfiguratorException configureFails(String resource) {
    String yaml = getClass().getResource(resource).toExternalForm();
    return assertThrows(ConfiguratorException.class, () -> ConfigurationAsCode.get().configure(yaml));
  }

  @Test
  @ConfiguredWithCode("Configuration-as-Code-Agents.yml")
  void rejectsAgentsOnItemAndGlobalRoles(JenkinsConfiguredWithCodeRule j) {
    assertThat(configureFails("Configuration-as-Code-Agents-item.yml").getMessage(),
        containsString("agents are only supported for agent roles, not item roles"));
    assertThat(configureFails("Configuration-as-Code-Agents-global.yml").getMessage(),
        containsString("agents are only supported for agent roles, not global roles"));
  }

  @Test
  @ConfiguredWithCode("Configuration-as-Code-Agents.yml")
  void rejectsAnEmptyAgentListInsteadOfMatchingEverything(JenkinsConfiguredWithCodeRule j) {
    assertThat(configureFails("Configuration-as-Code-Agents-empty.yml").getMessage(),
        containsString("agents must contain at least one agent"));
    // The earlier configuration stays in place.
    RoleBasedAuthorizationStrategy rbas = (RoleBasedAuthorizationStrategy) j.jenkins.getAuthorizationStrategy();
    assertThat(rbas.getRoleMap(RoleType.Slave).getRole("linux-builders").getAgents(), contains("linux-1", "linux-2"));
  }

  @Test
  @ConfiguredWithCode("Configuration-as-Code-Agents.yml")
  void rejectsPatternAndAgentsTogether(JenkinsConfiguredWithCodeRule j) {
    assertThat(configureFails("Configuration-as-Code-Agents-and-pattern.yml").getMessage(),
        containsString("set either pattern or agents, not both"));
  }
}
