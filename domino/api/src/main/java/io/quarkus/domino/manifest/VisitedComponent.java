package io.quarkus.domino.manifest;

import io.quarkus.domino.scm.ScmRevision;
import io.quarkus.maven.dependency.ArtifactCoords;
import io.quarkus.sbom.Purl;
import java.nio.file.Path;
import java.util.List;
import org.eclipse.aether.repository.RemoteRepository;

interface VisitedComponent {

    ScmRevision getRevision();

    ArtifactCoords getArtifactCoords();

    List<RemoteRepository> getRepositories();

    List<VisitedComponent> getDependencies();

    Purl getPurl();

    String getBomRef();

    Path getPath();
}
