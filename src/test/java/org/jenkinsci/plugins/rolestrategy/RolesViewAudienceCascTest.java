package org.jenkinsci.plugins.rolestrategy;

import static io.jenkins.plugins.casc.misc.Util.getJenkinsRoot;
import static io.jenkins.plugins.casc.misc.Util.toStringFromYamlFile;
import static io.jenkins.plugins.casc.misc.Util.toYamlString;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import io.jenkins.plugins.casc.model.Mapping;
import java.util.List;
import jenkins.model.dashboard.PinnedByDefaultViewProperty;
import org.junit.jupiter.api.Test;

@WithJenkinsConfiguredWithCode
class RolesViewAudienceCascTest {

  @Test
  @ConfiguredWithCode("Configuration-as-Code-pinned-view.yml")
  void configuresAndExportsTheRolesAViewIsPinnedFor(JenkinsConfiguredWithCodeRule j) throws Exception {
    PinnedByDefaultViewProperty property =
        j.jenkins.getView("Platform").getProperties().get(PinnedByDefaultViewProperty.class);
    assertThat(property.getAudience(), instanceOf(RolesViewAudience.class));
    assertEquals(List.of("payments-dev", "platform-dev"), ((RolesViewAudience) property.getAudience()).getNames());

    ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
    CNode platform = getJenkinsRoot(context).get("views").asSequence().stream()
        .map(view -> {
          try {
            return view.asMapping().get("list");
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        })
        .filter(view -> view != null)
        .findFirst().orElseThrow();
    String exported = toYamlString(((Mapping) platform).get("properties"));
    assertThat(exported, is(toStringFromYamlFile(this, "Configuration-as-Code-pinned-view-export.yml")));
  }
}
