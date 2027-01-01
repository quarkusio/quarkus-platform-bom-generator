package io.quarkus.bom.decomposer.maven;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.quarkus.maven.dependency.ArtifactCoords;
import org.apache.maven.model.interpolation.DefaultModelVersionProcessor;
import org.apache.maven.model.validation.DefaultModelValidator;
import org.apache.maven.plugin.MojoExecutionException;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MalformedExtensionCoordsTest {

    /**
     * An extension published with coordinates that Maven does not accept must fail the build,
     * rather than end up in the generated catalog.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "${project.groupId}:${project.artifactId}:${project.version}",
            "org.acme:acme-extension:${project.version}",
            "org.acme:acme extension:1.0"
    })
    void malformedCoordsAreRejected(String coords) {
        // the message must name the jar to fix, the value to look for and the file that contains it
        assertThatThrownBy(() -> validate(coords))
                .isInstanceOf(MojoExecutionException.class)
                .hasMessageContainingAll("org.acme:acme-extension:jar:1.0", coords, "quarkus-extension.yaml");
    }

    @Test
    void coordsWithOnlyMavenWarningsAreAccepted() {
        assertThatCode(() -> validate("org.acme:acme-extension:1.0SNAPSHOT")).doesNotThrowAnyException();
    }

    private static void validate(String coords) throws MojoExecutionException {
        final GeneratePlatformDescriptorJsonMojo mojo = new GeneratePlatformDescriptorJsonMojo();
        mojo.modelValidator = new DefaultModelValidator(new DefaultModelVersionProcessor());
        mojo.validateCoords(ArtifactCoords.fromString(coords),
                new DefaultArtifact("org.acme", "acme-extension", "jar", "1.0"));
    }
}
