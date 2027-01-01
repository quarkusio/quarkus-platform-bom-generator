package io.quarkus.bom.decomposer.maven;

import io.quarkus.bom.decomposer.maven.platformgen.PlatformReleaseWithMembersConfig;
import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.resolver.maven.BootstrapMavenContext;
import io.quarkus.bootstrap.resolver.maven.MavenArtifactResolver;
import io.quarkus.bootstrap.resolver.maven.workspace.LocalWorkspace;
import io.quarkus.bootstrap.resolver.maven.workspace.ModelUtils;
import io.quarkus.bootstrap.util.IoUtils;
import io.quarkus.fs.util.ZipUtils;
import io.quarkus.maven.dependency.ArtifactCoords;
import io.quarkus.maven.dependency.ArtifactKey;
import io.quarkus.registry.CatalogMergeUtility;
import io.quarkus.registry.catalog.Category;
import io.quarkus.registry.catalog.Extension;
import io.quarkus.registry.catalog.ExtensionCatalog;
import io.quarkus.registry.catalog.ExtensionOrigin;
import io.quarkus.util.GlobUtil;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.inject.Inject;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.validation.ModelValidator;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.MavenProjectHelper;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;

/**
 * This goal generates a platform JSON descriptor for a given platform BOM.
 */
@Mojo(name = "generate-platform-descriptor", threadSafe = true)
public class GeneratePlatformDescriptorJsonMojo extends AbstractMojo {

    public static class ExtensionDependencyCheck {
        public String versionPattern;
        public int checkDepth = Integer.MAX_VALUE;
    }

    @Parameter(property = "quarkusCoreGroupId", defaultValue = "io.quarkus")
    private String quarkusCoreGroupId;

    @Parameter(property = "quarkusCoreArtifactId", defaultValue = "quarkus-core")
    private String quarkusCoreArtifactId;

    @Parameter(property = "bomGroupId", defaultValue = "${project.groupId}")
    private String bomGroupId;

    @Parameter(property = "bomArtifactId", defaultValue = "${project.artifactId}")
    private String bomArtifactId;

    @Parameter(property = "bomVersion", defaultValue = "${project.version}")
    private String bomVersion;

    /**
     * A list of JSON Maven artifacts containing extension catalog metadata overrides.
     * If both {@link #overridesFile} and this parameter are configured, the overrides
     * from the Maven artifacts will be applied before the local ones configured with {@link #overridesFile}.
     */
    @Parameter
    private List<String> metadataOverrideArtifacts = List.of();

    /** file used for overrides - overridesFiles takes precedence over this file. **/
    @Parameter(property = "overridesFile", defaultValue = "${project.basedir}/src/main/resources/extensions-overrides.json")
    private String overridesFile;

    @Parameter(property = "outputFile", defaultValue = "${project.build.directory}/${project.artifactId}-${project.version}-${project.version}.json")
    private File outputFile;

    @Parameter(defaultValue = "${project}", readonly = true)
    MavenProject project;
    @Component
    MavenProjectHelper projectHelper;

    @Parameter(defaultValue = "${session}", readonly = true)
    MavenSession session;

    /**
     * Platform stack info
     */
    @Parameter(required = false)
    PlatformReleaseWithMembersConfig platformRelease;

    /**
     * Enabling this parameter will generate platform release metadata for the platform descriptor.
     * The release info will include only this descriptor as a member.
     * <p/>
     * If this parameter is enabled and {@link #platformRelease} parameter is provided, the goal execution
     * will fail with an error indicating that only one of these two parameters can be used at a time.
     */
    @Parameter
    boolean generateReleaseInfo;

    /**
     * A set of artifact group ID's that should be excluded from of the BOM and the descriptor.
     * This can speed up the process by preventing the download of artifacts that are not required.
     */
    @Parameter
    private Set<String> ignoredGroupIds = new HashSet<>(0);

    @Parameter
    private Set<String> ignoredArtifacts = new HashSet<>(0);

    /**
     * A set of group IDs artifacts of which should be checked to be extensions and if so, included into the
     * generated descriptor. If this parameter is configured, artifacts with group IDs that aren't found
     * among the configured set will be ignored. However, this will not prevent extensions that are inherited
     * from parent platforms with different group IDs to be included into the generated descriptor.
     */
    @Parameter
    private Set<String> processGroupIds = new HashSet<>(1);

    /**
     * Skips the check for the descriptor's artifactId naming convention
     */
    @Parameter
    private boolean skipArtifactIdCheck;

    /**
     * Skips the check for the BOM to contain the generated platform JSON descriptor
     */
    @Parameter(property = "skipBomCheck")
    private boolean skipBomCheck;

    /**
     * Skips the check for categories referenced from the extensions to be listed in the generated descriptor
     */
    @Parameter(property = "skipCategoryCheck")
    boolean skipCategoryCheck;

    @Parameter(property = "resolveDependencyManagement")
    boolean resolveDependencyManagement;

    @Parameter(required = false)
    String quarkusCoreVersion;

    @Parameter(required = false)
    String upstreamQuarkusCoreVersion;

    @Parameter(required = false)
    ExtensionDependencyCheck extensionDependencyCheck;

    /**
     * Whether to enable workspace discovery for the Quarkus Maven artifact resolver
     */
    @Parameter(property = "workspaceDiscovery")
    boolean workspaceDiscovery;

    @Component
    RepositorySystem repoSystem;

    @Parameter(defaultValue = "${repositorySystemSession}", readonly = true)
    RepositorySystemSession repoSession;

    @Parameter(defaultValue = "${project.remoteProjectRepositories}", readonly = true, required = true)
    List<RemoteRepository> repos;

    @Component
    QuarkusWorkspaceProvider bootstrapProvider;

    @Inject
    ModelValidator modelValidator;

    MavenArtifactResolver resolver;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {

        final Artifact jsonArtifact = new DefaultArtifact(project.getGroupId(), project.getArtifactId(), project.getVersion(),
                "json", project.getVersion());
        if (!skipArtifactIdCheck) {
            final String expectedArtifactId = bomArtifactId + BootstrapConstants.PLATFORM_DESCRIPTOR_ARTIFACT_ID_SUFFIX;
            if (!jsonArtifact.getArtifactId().equals(expectedArtifactId)) {
                throw new MojoExecutionException(
                        "The project's artifactId " + project.getArtifactId() + " is expected to be " + expectedArtifactId);
            }
            if (!jsonArtifact.getGroupId().equals(bomGroupId)) {
                throw new MojoExecutionException("The project's groupId " + project.getGroupId()
                        + " is expected to match the groupId of the BOM which is " + bomGroupId);
            }
            if (!jsonArtifact.getVersion().equals(bomVersion)) {
                throw new MojoExecutionException("The project's version " + project.getVersion()
                        + " is expected to match the version of the BOM which is " + bomVersion);
            }
        }

        // Get the BOM artifact
        final DefaultArtifact bomArtifact = new DefaultArtifact(bomGroupId, bomArtifactId, "", "pom", bomVersion);
        info("Generating catalog of extensions for %s", bomArtifact);

        // if the BOM is generated and has replaced the original one, to pick up the generated content
        // we should read the dependencyManagement from the generated pom.xml
        List<Dependency> deps;
        if (resolveDependencyManagement) {
            getLog().debug("Resolving dependencyManagement from the artifact descriptor");
            deps = dependencyManagementFromDescriptor(bomArtifact);
        } else {
            deps = dependencyManagementFromResolvedPom(bomArtifact);
        }
        if (deps.isEmpty()) {
            getLog().warn("BOM " + bomArtifact + " does not include any dependency");
            return;
        }

        final List<OverrideInfo> allOverrides = new ArrayList<>();
        if (!metadataOverrideArtifacts.isEmpty()) {
            for (String s : metadataOverrideArtifacts) {
                final ArtifactCoords coords = ArtifactCoords.fromString(s);
                final File f;
                try {
                    f = repoSystem.resolveArtifact(repoSession, new ArtifactRequest().setArtifact(new DefaultArtifact(
                            coords.getGroupId(), coords.getArtifactId(), coords.getClassifier(), coords.getType(),
                            coords.getVersion())).setRepositories(repos))
                            .getArtifact().getFile();
                } catch (ArtifactResolutionException e) {
                    throw new MojoExecutionException("Failed to resolve metadata override artifact " + coords, e);
                }
                allOverrides.add(getOverrideInfo(f));
            }
        }
        for (String path : overridesFile.split(",")) {
            final File f = new File(path.trim());
            if (!f.exists()) {
                continue;
            }
            allOverrides.add(getOverrideInfo(f));
        }

        final ExtensionCatalog.Mutable platformJson = ExtensionCatalog.builder();
        final String platformId = jsonArtifact.getGroupId() + ":" + jsonArtifact.getArtifactId() + ":"
                + jsonArtifact.getClassifier()
                + ":" + jsonArtifact.getExtension() + ":" + jsonArtifact.getVersion();
        platformJson.setId(platformId);
        platformJson.setBom(ArtifactCoords.pom(bomGroupId, bomArtifactId, bomVersion));
        platformJson.setPlatform(true);

        final List<Artifact> importedDescriptors = deps.stream().filter(
                d -> d.getArtifact().getArtifactId().endsWith(BootstrapConstants.PLATFORM_DESCRIPTOR_ARTIFACT_ID_SUFFIX)
                        && d.getArtifact().getExtension().equals("json")
                        && !(d.getArtifact().getArtifactId().equals(jsonArtifact.getArtifactId())
                                && d.getArtifact().getGroupId().equals(jsonArtifact.getGroupId())))
                .map(d -> new DefaultArtifact(d.getArtifact().getGroupId(), d.getArtifact().getArtifactId(),
                        d.getArtifact().getClassifier(), d.getArtifact().getExtension(), d.getArtifact().getVersion()))
                .collect(Collectors.toList());

        Map<ArtifactKey, Extension> inheritedExtensions = Map.of();
        if (!importedDescriptors.isEmpty()) {
            final MavenArtifactResolver mvnResolver = getResolver();
            final List<ExtensionCatalog> importedCatalogs = new ArrayList<>(importedDescriptors.size());
            try {
                for (Artifact a : importedDescriptors) {
                    importedCatalogs.add(ExtensionCatalog.fromFile(mvnResolver.resolve(a).getArtifact().getFile().toPath()));
                }
            } catch (Exception e) {
                throw new MojoExecutionException("Failed to resolver inherited platform descriptor", e);
            }
            final ExtensionCatalog baseCatalog = CatalogMergeUtility.merge(importedCatalogs);
            List<ExtensionOrigin> derivedFrom = baseCatalog.getDerivedFrom();
            if (baseCatalog.getId() != null) {
                derivedFrom = new ArrayList<>(derivedFrom);
                final ExtensionOrigin.Mutable origin = ExtensionOrigin.builder();
                origin.setId(baseCatalog.getId());
                origin.setPlatform(baseCatalog.isPlatform());
                origin.setBom(baseCatalog.getBom());
                derivedFrom.add(origin);
            }
            platformJson.setDerivedFrom(derivedFrom);
            baseCatalog.getCategories().forEach(c -> platformJson.addCategory(c.mutable()));

            final Collection<Extension> extensions = baseCatalog.getExtensions();
            if (!extensions.isEmpty()) {
                inheritedExtensions = new HashMap<>(extensions.size());
                for (Extension e : extensions) {
                    inheritedExtensions.put(e.getArtifact().getKey(), (Extension) e);
                }
            }

            platformJson.setMetadata(baseCatalog.getMetadata());
        }

        Set<ArtifactKey> ignoredKeys = Set.of();
        List<Pattern> ignoredPatterns = List.of();
        if (!ignoredArtifacts.isEmpty()) {
            for (String coordsStr : ignoredArtifacts) {
                if (coordsStr.contains("*")) {
                    if (ignoredPatterns.isEmpty()) {
                        ignoredPatterns = new ArrayList<>();
                    }
                    ignoredPatterns.add(Pattern.compile(GlobUtil.toRegexPattern(coordsStr)));
                } else {
                    if (ignoredKeys.isEmpty()) {
                        ignoredKeys = new HashSet<>();
                    }
                    ignoredKeys.add(ArtifactKey.fromString(coordsStr));
                }
            }
        }

        // Create a JSON array of extension descriptors
        final Set<String> referencedCategories = new HashSet<>();
        boolean jsonFoundInBom = false;
        for (Dependency dep : deps) {
            final Artifact artifact = dep.getArtifact();

            // checking whether the descriptor is present in the BOM
            if (!skipBomCheck && !jsonFoundInBom) {
                jsonFoundInBom = artifact.getArtifactId().equals(jsonArtifact.getArtifactId())
                        && artifact.getGroupId().equals(jsonArtifact.getGroupId())
                        && artifact.getExtension().equals(jsonArtifact.getExtension())
                        && artifact.getClassifier().equals(jsonArtifact.getClassifier())
                        && artifact.getVersion().equals(jsonArtifact.getVersion());
            }

            // filtering non jar artifacts
            if (!artifact.getExtension().equals("jar")
                    || "javadoc".equals(artifact.getClassifier())
                    || "tests".equals(artifact.getClassifier())
                    || "sources".equals(artifact.getClassifier())
                    || artifact.getArtifactId().endsWith("-deployment")) {
                continue;
            }

            if (quarkusCoreVersion == null && artifact.getArtifactId().equals(quarkusCoreArtifactId)
                    && artifact.getGroupId().equals(quarkusCoreGroupId)) {
                quarkusCoreVersion = artifact.getVersion();
            }

            if (processGroupIds.isEmpty()) {
                if (ignoredGroupIds.contains(artifact.getGroupId())) {
                    continue;
                }
            } else if (!processGroupIds.contains(artifact.getGroupId())) {
                continue;
            }

            if (!ignoredKeys.isEmpty() && ignoredKeys.contains(getKey(artifact))) {
                continue;
            }
            if (!ignoredPatterns.isEmpty()) {
                boolean ignore = false;
                for (int i = 0; i < ignoredPatterns.size() && !ignore; ++i) {
                    if (ignoredPatterns
                            .get(i).matcher(artifact.getGroupId() + ":" + artifact.getArtifactId() + ":"
                                    + artifact.getClassifier() + ":" + artifact.getExtension() + ":" + artifact.getVersion())
                            .matches()) {
                        ignore = true;
                    }
                }
                if (ignore) {
                    continue;
                }
            }

            var ext = inheritedExtensions.isEmpty() ? null
                    : inheritedExtensions.get(ArtifactKey.of(artifact.getGroupId(), artifact.getArtifactId(),
                            artifact.getClassifier(), artifact.getExtension()));
            Extension.Mutable extension = ext == null ? null : ext.mutable();
            final List<ExtensionOrigin> origins;
            if (extension == null) {
                try {
                    extension = processDependency(
                            repoSystem.resolveArtifact(repoSession,
                                    new ArtifactRequest().setRepositories(repos).setArtifact(artifact))
                                    .getArtifact(),
                            deps);
                } catch (ArtifactResolutionException e) {
                    // there are some parent poms that appear as jars for some reason
                    debug("Failed to resolve dependency %s defined in %s", artifact, bomArtifact);
                } catch (IOException e) {
                    throw new MojoExecutionException("Failed to process dependency " + artifact, e);
                }
                if (extension == null) {
                    continue;
                }
                origins = List.of(platformJson);
            } else {
                origins = new ArrayList<>(extension.getOrigins().size() + 1);
                origins.addAll(extension.getOrigins());
                origins.add(platformJson);
            }
            extension.setOrigins(origins);

            String key = extensionId(extension);
            for (OverrideInfo info : allOverrides) {
                final Extension extOverride = info.getExtOverrides().get(key);
                if (extOverride != null) {
                    extension = mergeObject(extension, extOverride);
                }
            }
            validateCoords(extension.getArtifact(), artifact);
            platformJson.addExtension(extension);

            if (!skipCategoryCheck) {
                try {
                    @SuppressWarnings("unchecked")
                    final Collection<String> extCategories = (Collection<String>) extension.getMetadata()
                            .get("categories");
                    if (extCategories != null) {
                        referencedCategories.addAll(extCategories);
                    }
                } catch (ClassCastException e) {
                    getLog().warn("Failed to cast the extension categories list to java.util.Collection<String>", e);
                }
            }
        }

        if (!skipBomCheck && !jsonFoundInBom) {
            throw new MojoExecutionException(
                    "Failed to locate " + jsonArtifact + " in the dependencyManagement section of " + bomArtifact);
        }
        if (quarkusCoreVersion == null) {
            throw new MojoExecutionException("Failed to determine the Quarkus Core version for " + bomArtifact);
        }
        platformJson.setQuarkusCoreVersion(quarkusCoreVersion);
        if (upstreamQuarkusCoreVersion != null && !upstreamQuarkusCoreVersion.isBlank()) {
            platformJson.setUpstreamQuarkusCoreVersion(upstreamQuarkusCoreVersion);
        }

        for (OverrideInfo info : allOverrides) {
            if (info.getTheRest() != null) {
                applyCategoryOverrides(platformJson, info.getTheRest().getCategories());
            }
            if (!info.getTheRest().getMetadata().isEmpty()) {
                if (platformJson.getMetadata().isEmpty()) {
                    platformJson.setMetadata(info.getTheRest().getMetadata());
                } else {
                    platformJson.getMetadata().putAll(info.getTheRest().getMetadata());
                }
            }
        }

        addReleaseInfo(platformJson);
        validateCategories(platformJson, referencedCategories);

        // Write the JSON to the output file
        final File outputDir = outputFile.getParentFile();
        if (outputFile.exists()) {
            outputFile.delete();
        } else if (!outputDir.exists()) {
            if (!outputDir.mkdirs()) {
                throw new MojoExecutionException("Failed to create output directory " + outputDir);
            }
        }
        try {
            platformJson.build().persist(outputFile.toPath().getParent().resolve(outputFile.getName()));
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to persist the platform descriptor", e);
        }
        info("Extensions file written to %s", outputFile);

        // this is necessary to sometimes be able to resolve the artifacts from the workspace
        final File published = new File(project.getBuild().getDirectory(), LocalWorkspace.getFileName(jsonArtifact));
        if (!outputDir.equals(published)) {
            try {
                IoUtils.copy(outputFile.toPath(), published.toPath());
            } catch (IOException e) {
                throw new MojoExecutionException("Failed to copy " + outputFile + " to " + published);
            }
        }
        projectHelper.attachArtifact(project, jsonArtifact.getExtension(), jsonArtifact.getClassifier(), published);

        if (extensionDependencyCheck != null && extensionDependencyCheck.versionPattern != null
                && !extensionDependencyCheck.versionPattern.isEmpty()) {
            final List<String> errors = ExtensionDependencyVersionChecker.builder()
                    .setRepositorySystem(repoSystem)
                    .setRepositorySystemSession(repoSession)
                    .setRemoteRepositories(repos)
                    .setVersionPattern(extensionDependencyCheck.versionPattern)
                    .setDepth(extensionDependencyCheck.checkDepth)
                    .build()
                    .checkDependencyVersions(platformJson);
            if (!errors.isEmpty()) {
                getLog().error("Extension dependency version pattern check failures:");
                for (int i = 0; i < errors.size(); ++i) {
                    getLog().error((i + 1) + ") " + errors.get(i));
                }
                throw new MojoExecutionException(
                        "Extension dependency version pattern check has failed. Please consult the error messages logged above.");
            }
        }
    }

    private void addReleaseInfo(ExtensionCatalog.Mutable platformJson) throws MojoExecutionException {
        if (platformRelease == null) {
            if (generateReleaseInfo) {
                var version = platformJson.getBom().getVersion();
                var dot = version.indexOf('.');
                if (dot > 0) {
                    var nextDot = version.indexOf('.', dot + 1);
                    if (nextDot > 0) {
                        dot = nextDot;
                    }
                }
                var stream = dot <= 0 ? version : version.substring(0, dot);
                platformRelease = new PlatformReleaseWithMembersConfig();
                platformRelease.setPlatformKey(platformJson.getBom().getGroupId());
                platformRelease.setStream(stream);
                platformRelease.setVersion(version);
                platformRelease.addMember(platformJson.getId());
            } else {
                return;
            }
        } else if (generateReleaseInfo) {
            throw new MojoExecutionException(
                    "Parameter generateReleaseInfo can't be set to true when platformRelease is configured explicitly");
        }
        platformJson.getMetadata().put("platform-release", platformRelease);
    }

    static void applyCategoryOverrides(ExtensionCatalog.Mutable platformJson, List<Category> overrides) {
        if (overrides.isEmpty()) {
            return;
        }
        final List<Category> categories = new ArrayList<>(platformJson.getCategories());
        for (Category c : overrides) {
            final int i = indexOfCategory(categories, c.getId());
            if (i < 0) {
                categories.add(c.mutable());
                continue;
            }
            final Category.Mutable jsonC = categories.get(i).mutable();
            if (c.getDescription() != null) {
                jsonC.setDescription(c.getDescription());
            }
            if (!c.getMetadata().isEmpty()) {
                // the existing metadata map may be unmodifiable
                final Map<String, Object> metadata = new HashMap<>(jsonC.getMetadata());
                metadata.putAll(c.getMetadata());
                jsonC.setMetadata(metadata);
            }
            if (c.getName() != null) {
                jsonC.setName(c.getName());
            }
            categories.set(i, jsonC);
        }
        platformJson.setCategories(categories);
    }

    private static int indexOfCategory(List<Category> categories, String id) {
        for (int i = 0; i < categories.size(); ++i) {
            if (categories.get(i).getId().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private void validateCategories(ExtensionCatalog.Mutable platformJson, Set<String> referencedCategories)
            throws MojoExecutionException {
        // make sure all the categories referenced by extensions are actually present in
        // the platform descriptor
        if (!skipCategoryCheck) {
            final Set<String> catalogCategories = platformJson.getCategories().stream().map(Category::getId)
                    .collect(Collectors.toSet());
            if (!catalogCategories.containsAll(referencedCategories)) {
                final List<String> missing = referencedCategories.stream().filter(c -> !catalogCategories.contains(c))
                        .collect(Collectors.toList());
                final StringBuilder buf = new StringBuilder();
                buf.append(
                        "The following categories referenced from extensions are missing from the generated catalog: ");
                buf.append(missing.get(0));
                for (int i = 1; i < missing.size(); ++i) {
                    buf.append(", ").append(missing.get(i));
                }
                throw new MojoExecutionException(buf.toString());
            }
        }
    }

    private MavenArtifactResolver getResolver() {
        if (resolver == null) {
            var config = BootstrapMavenContext.config()
                    .setRemoteRepositories(repos)
                    .setWorkspaceDiscovery(workspaceDiscovery);
            if (!workspaceDiscovery) {
                config.setRepositorySystem(repoSystem)
                        .setRepositorySystemSession(repoSession);
            }
            resolver = bootstrapProvider.createArtifactResolver(config);
        }
        return resolver;
    }

    private List<Dependency> dependencyManagementFromDescriptor(Artifact bomArtifact) throws MojoExecutionException {
        try {
            return repoSystem.readArtifactDescriptor(repoSession,
                    new ArtifactDescriptorRequest().setRepositories(repos)
                            .setArtifact(bomArtifact))
                    .getManagedDependencies();
        } catch (ArtifactDescriptorException e) {
            throw new MojoExecutionException("Failed to read descriptor of " + bomArtifact, e);
        }
    }

    private List<Dependency> dependencyManagementFromResolvedPom(Artifact bomArtifact) throws MojoExecutionException {
        Model rawModel = null;
        Properties projectProperties = null;
        for (var project : session.getAllProjects()) {
            if (project.getArtifactId().equals(bomArtifact.getArtifactId())
                    && project.getVersion().equals(bomArtifact.getVersion())
                    && project.getGroupId().equals(bomArtifact.getGroupId())) {
                if (getLog().isDebugEnabled()) {
                    getLog().debug("Found a project module for " + bomArtifact);
                }
                rawModel = project.getOriginalModel();
                projectProperties = project.getProperties();
                projectProperties.setProperty("project.groupId", project.getGroupId());
                projectProperties.setProperty("project.artifactId", project.getArtifactId());
                projectProperties.setProperty("project.version", project.getVersion());
                break;
            }
        }
        if (rawModel == null) {
            final Path pomXml;
            try {
                pomXml = repoSystem.resolveArtifact(repoSession,
                        new ArtifactRequest().setArtifact(bomArtifact).setRepositories(repos))
                        .getArtifact().getFile().toPath();
            } catch (ArtifactResolutionException e) {
                throw new MojoExecutionException("Failed to resolve " + bomArtifact, e);
            }
            try {
                if (getLog().isDebugEnabled()) {
                    getLog().debug("Reading dependencyManagement from " + pomXml);
                }
                rawModel = ModelUtils.readModel(pomXml);
            } catch (IOException e) {
                throw new MojoExecutionException("Failed to parse " + pomXml, e);
            }
            projectProperties = rawModel.getProperties();
            projectProperties.setProperty("project.groupId", ModelUtils.getGroupId(rawModel));
            projectProperties.setProperty("project.artifactId", rawModel.getArtifactId());
            projectProperties.setProperty("project.version", ModelUtils.getVersion(rawModel));
        }
        return readDependencyManagement(rawModel, projectProperties);
    }

    private List<Dependency> readDependencyManagement(Model bomModel, Properties bomProperties) throws MojoExecutionException {
        // if the POM has a parent then we better resolve the descriptor
        if (bomModel.getParent() != null) {
            getLog().warn(bomModel.getPomFile()
                    + " has a parent but the resolveDependencyManagement is false, dependency constraints from the parent hierarchy will be ignored");
        }
        if (bomModel.getDependencyManagement() == null) {
            return List.of();
        }
        final List<org.apache.maven.model.Dependency> modelDeps = bomModel.getDependencyManagement().getDependencies();
        if (modelDeps.isEmpty()) {
            return List.of();
        }
        final List<Dependency> deps = new ArrayList<>(modelDeps.size());
        for (org.apache.maven.model.Dependency modelDep : modelDeps) {
            final Artifact artifact = new DefaultArtifact(resolvePropertyValue(modelDep.getGroupId(), bomProperties),
                    resolvePropertyValue(modelDep.getArtifactId(), bomProperties),
                    resolvePropertyValue(modelDep.getClassifier(), bomProperties),
                    resolvePropertyValue(modelDep.getType(), bomProperties),
                    resolvePropertyValue(modelDep.getVersion(), bomProperties));
            // exclusions aren't relevant in this context
            deps.add(new Dependency(artifact, modelDep.getScope(), modelDep.isOptional(), List.of()));
        }
        return deps;
    }

    private static String resolvePropertyValue(String value, Properties props) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        StringBuilder sb = null;
        int offset = 0;
        int lastAppend = 0;
        while (offset < value.length()) {
            int start = value.indexOf("${", offset);
            if (start < 0) {
                break;
            }
            int end = value.indexOf('}', start + 1);
            if (end < 0) {
                break;
            }
            var propName = value.substring(start + 2, end);
            var propValue = props.getProperty(propName);
            if (propValue != null) {
                if (sb == null) {
                    sb = new StringBuilder(value.length());
                }
                if (start > lastAppend) {
                    sb.append(value, lastAppend, start);
                }
                sb.append(propValue);
                lastAppend = end + 1;
            }
            offset = end + 1;
        }
        if (sb != null) {
            if (lastAppend < value.length()) {
                sb.append(value, lastAppend, value.length());
            }
            return sb.toString();
        }
        return value;
    }

    private Extension.Mutable processDependency(Artifact artifact, List<Dependency> bomDependencies)
            throws IOException, MojoExecutionException {
        final Path path = artifact.getFile().toPath();
        if (Files.isDirectory(path)) {
            return processMetaInfDir(artifact, path.resolve(BootstrapConstants.META_INF), bomDependencies);
        } else {
            try (FileSystem artifactFs = ZipUtils.newFileSystem(path)) {
                return processMetaInfDir(artifact, artifactFs.getPath(BootstrapConstants.META_INF), bomDependencies);
            }
        }
    }

    /**
     * Load and return javax.jsonObject based on yaml, json or properties file.
     *
     * @param artifact
     * @param metaInfDir
     * @return
     * @throws IOException
     * @throws MojoExecutionException
     */
    private Extension.Mutable processMetaInfDir(Artifact artifact, Path metaInfDir, List<Dependency> bomDependencies)
            throws IOException, MojoExecutionException {

        if (!Files.exists(metaInfDir)) {
            return null;
        }

        Path yaml = metaInfDir.resolve(BootstrapConstants.QUARKUS_EXTENSION_FILE_NAME);
        if (Files.exists(yaml)) {
            return processPlatformArtifact(artifact, yaml, bomDependencies);
        }

        Extension.Mutable e = null;
        final Path props = metaInfDir.resolve(BootstrapConstants.DESCRIPTOR_FILE_NAME);
        if (Files.exists(props)) {
            e = Extension.builder();
            e.setArtifact(ArtifactCoords.of(artifact.getGroupId(), artifact.getArtifactId(),
                    artifact.getClassifier(), artifact.getExtension(), artifact.getVersion()));
            e.setName(artifact.getArtifactId());
        }
        return e;
    }

    private Extension.Mutable processPlatformArtifact(Artifact artifact, Path descriptor, List<Dependency> bomDependencies)
            throws IOException, MojoExecutionException {
        final Extension.Mutable legacy = Extension.mutableFromFile(descriptor);
        final Extension.Mutable object = transformLegacyToNew(legacy);
        // Resolve integrates versions from BOM
        resolveIntegratesVersions(object, bomDependencies);
        if (object.getArtifact() == null) {
            throw new MojoExecutionException(descriptor + " of " + artifact
                    + " is missing the artifact coordinates, please make sure the extension metadata is complete");
        }
        debug("Adding Quarkus extension %s", object.getArtifact());
        return object;
    }

    void validateCoords(ArtifactCoords coords, Artifact artifact) throws MojoExecutionException {
        final Model model = new Model();
        // the version of the POM format required by the validator
        model.setModelVersion("4.0.0");
        model.setGroupId(coords.getGroupId());
        model.setArtifactId(coords.getArtifactId());
        model.setVersion(coords.getVersion());
        final List<String> errors = validateModel(model);
        if (!errors.isEmpty()) {
            throw new MojoExecutionException("Extension " + artifact + " has malformed artifact coordinates "
                    + coords.toCompactCoords() + " in its " + BootstrapConstants.QUARKUS_EXTENSION_FILE_NAME + ": "
                    + String.join(" ", errors));
        }
    }

    private List<String> validateModel(Model model) {
        final List<String> errors = new ArrayList<>();
        modelValidator.validateEffectiveModel(model, new DefaultModelBuildingRequest(), problem -> {
            if (problem.getSeverity() != ModelProblem.Severity.WARNING) {
                errors.add(problem.getMessage());
            }
        });
        return errors;
    }

    private String extensionId(Extension extObject) {
        return extObject.getArtifact().getGroupId() + ":" + extObject.getArtifact().getArtifactId();
    }

    private Extension.Mutable mergeObject(Extension.Mutable extObject, Extension extOverride) {
        final ArtifactCoords overrideCoords = extOverride.getArtifact();
        if (overrideCoords != null) {
            if (overrideCoords.getGroupId() != null && overrideCoords.getArtifactId() != null
                    && overrideCoords.getVersion() != null) {
                extObject.setArtifact(overrideCoords);
            } else {
                final ArtifactCoords originalCoords = extObject.getArtifact();
                extObject.setArtifact(ArtifactCoords.of(
                        overrideCoords.getGroupId() == null ? originalCoords.getGroupId() : overrideCoords.getGroupId(),
                        overrideCoords.getArtifactId() == null ? originalCoords.getArtifactId()
                                : overrideCoords.getArtifactId(),
                        overrideCoords.getClassifier(),
                        overrideCoords.getType() == null ? originalCoords.getType() : overrideCoords.getType(),
                        overrideCoords.getVersion() == null ? originalCoords.getVersion() : overrideCoords.getVersion()));
            }
        }
        if (!extOverride.getMetadata().isEmpty()) {
            if (extObject.getMetadata().isEmpty()) {
                extObject.setMetadata(extOverride.getMetadata());
            } else {
                extObject.getMetadata().putAll(extOverride.getMetadata());
            }
        }
        if (extOverride.getName() != null) {
            extObject.setName(extOverride.getName());
        }
        if (!extOverride.getOrigins().isEmpty()) {
            extObject.setOrigins(extOverride.getOrigins());
        }
        return extObject;
    }

    private void info(String msg, Object... args) {
        if (!getLog().isInfoEnabled()) {
            return;
        }
        if (args.length == 0) {
            getLog().info(msg);
            return;
        }
        getLog().info(String.format(msg, args));
    }

    private void debug(String msg, Object... args) {
        if (!getLog().isDebugEnabled()) {
            return;
        }
        if (args.length == 0) {
            getLog().debug(msg);
            return;
        }
        getLog().debug(String.format(msg, args));
    }

    private Extension.Mutable transformLegacyToNew(Extension.Mutable extObject) {
        final Map<String, Object> metadata = extObject.getMetadata();
        final Object labels = metadata.get("labels");
        if (labels != null) {
            metadata.put("keywords", labels);
            metadata.remove("labels");
        }
        return extObject;
    }

    @SuppressWarnings("unchecked")
    private void resolveIntegratesVersions(Extension.Mutable extObject, List<Dependency> bomDependencies)
            throws MojoExecutionException {
        if (bomDependencies == null) {
            if (getLog().isDebugEnabled()) {
                debug("bomDependencies is null, skipping integrates resolution");
            }
            return;
        }

        final Map<String, Object> metadata = extObject.getMetadata();
        final Object integratesObj = metadata.get("integrates");
        if (integratesObj == null) {
            return;
        }

        if (!(integratesObj instanceof List)) {
            throw new MojoExecutionException("Extension " + extObject.getArtifact()
                    + " has invalid 'integrates' metadata: expected a List but got "
                    + integratesObj.getClass().getName());
        }

        if (getLog().isDebugEnabled()) {
            debug("Processing integrates for extension: %s", extObject.getArtifact());
            debug("BOM has %d managed dependencies", bomDependencies.size());
            for (Dependency dep : bomDependencies) {
                debug("  BOM dependency: %s:%s:%s",
                        dep.getArtifact().getGroupId(),
                        dep.getArtifact().getArtifactId(),
                        dep.getArtifact().getVersion());
            }
        }

        List<Map<String, String>> integratesList = (List<Map<String, String>>) integratesObj;
        for (int i = 0; i < integratesList.size(); i++) {
            Map<String, String> integrates = integratesList.get(i);

            // Validate mandatory fields
            String name = integrates.get("name");
            String artifact = integrates.get("artifact");
            String version = integrates.get("version");

            if (name == null || name.isEmpty()) {
                throw new MojoExecutionException("Extension " + extObject.getArtifact()
                        + " has 'integrates' entry at index " + i + " missing mandatory 'name' field");
            }
            if (artifact == null || artifact.isEmpty()) {
                throw new MojoExecutionException("Extension " + extObject.getArtifact()
                        + " has 'integrates' entry at index " + i + " (name: '" + name
                        + "') missing mandatory 'artifact' field");
            }
            if (version == null || version.isEmpty()) {
                throw new MojoExecutionException("Extension " + extObject.getArtifact()
                        + " has 'integrates' entry at index " + i + " (name: '" + name
                        + "') missing mandatory 'version' field");
            }

            // Parse artifact coordinates (format: "groupId:artifactId")
            String[] parts = artifact.split(":");
            if (parts.length != 2) {
                throw new MojoExecutionException("Extension " + extObject.getArtifact()
                        + " has 'integrates' entry '" + name + "' with invalid artifact format: '" + artifact
                        + "'. Expected format: 'groupId:artifactId'");
            }

            String groupId = parts[0];
            String artifactId = parts[1];

            // Look up artifact in BOM
            String bomVersion = null;
            for (Dependency dep : bomDependencies) {
                if (dep.getArtifact().getGroupId().equals(groupId)
                        && dep.getArtifact().getArtifactId().equals(artifactId)) {
                    bomVersion = dep.getArtifact().getVersion();
                    break;
                }
            }

            // If found in BOM, validate and override version if different
            if (bomVersion != null) {
                if (!version.equals(bomVersion)) {
                    getLog().info("Upgrading " + name + " " + version + " -> " + bomVersion + " in "
                            + extObject.getArtifact() + "'s extension metadata to match the version of " + artifact
                            + " in Platform BOMs");
                    integrates.put("version", bomVersion);
                }
            }
            // If not in BOM, keep the provided version as-is (no action needed)
        }
    }

    public OverrideInfo getOverrideInfo(File overridesFile) throws MojoExecutionException {
        if (!overridesFile.isFile()) {
            throw new MojoExecutionException(overridesFile + " is not a file");
        }
        // Read the overrides file for the extensions (if it exists)
        final Map<String, Extension> extOverrides = new HashMap<>();
        info("Loading overrides file %s", overridesFile);
        final ExtensionCatalog overridesObject;
        try {
            overridesObject = ExtensionCatalog.fromFile(overridesFile.toPath());
            final Collection<Extension> extensionsOverrides = overridesObject.getExtensions();
            if (!extensionsOverrides.isEmpty()) {
                // Put the extension overrides into a map keyed to their GAV
                for (Extension extOverride : extensionsOverrides) {
                    extOverrides.put(extensionId(extOverride), extOverride);
                }
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to read " + overridesFile, e);
        }
        return new OverrideInfo(extOverrides, overridesObject);
    }

    private static class OverrideInfo {
        private Map<String, Extension> extOverrides;
        private ExtensionCatalog theRest;

        public OverrideInfo(Map<String, Extension> extOverrides,
                ExtensionCatalog theRest) {
            this.extOverrides = extOverrides;
            this.theRest = theRest;
        }

        public Map<String, Extension> getExtOverrides() {
            return extOverrides;
        }

        public ExtensionCatalog getTheRest() {
            return theRest;
        }
    }

    private static ArtifactKey getKey(Artifact a) {
        return ArtifactKey.of(a.getGroupId(), a.getArtifactId(), a.getClassifier(), a.getExtension());
    }
}
