import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const policy = JSON.parse(readFileSync(new URL('../config/dependency-profile-policy.json', import.meta.url), 'utf8'));
const lock = JSON.parse(readFileSync(new URL('../config/dependency-admission/release-artifact-lock.json', import.meta.url), 'utf8'));
const settings = readFileSync(new URL('../settings.gradle.kts', import.meta.url), 'utf8');
const launcherBuild = readFileSync(new URL('../launcher/build.gradle.kts', import.meta.url), 'utf8');
const providerBuild = readFileSync(new URL('../providers/aws-postgresql/build.gradle.kts', import.meta.url), 'utf8');
const gradleProperties = readFileSync(new URL('../gradle.properties', import.meta.url), 'utf8');

test('development source composites are explicit and never release eligible', () => {
  assert.equal(policy.schemaVersion, 'media.dependency-profile-policy.v1');
  assert.equal(policy.defaultProfile, 'DEV_SOURCE_COMPOSITE');
  assert.equal(policy.profiles.DEV_SOURCE_COMPOSITE.releaseEligible, false);
  assert.match(settings, /orElse\("DEV_SOURCE_COMPOSITE"\)/u);
  assert.match(settings, /sourceCompositeEnabled = mediaDependencyProfile == "DEV_SOURCE_COMPOSITE"/u);
  assert.match(settings, /val artifactOnlyExcludedProjectPaths = setOf\([\s\S]*"adapters\/data-cloud-media"[\s\S]*"adapters\/ledger"[\s\S]*"integration-tests"[\s\S]*"modules\/integration-tests"/u);
  assert.match(settings, /!isArtifactOnlyExcludedProject\(relativePath\)/u);
});

test('development artifact-only profile pins staged source artifacts for isolated consumer verification', () => {
  const developmentArtifacts = policy.profiles.DEV_ARTIFACT_ONLY;
  assert.equal(developmentArtifacts.status, 'READY');
  assert.equal(developmentArtifacts.releaseEligible, false);
  assert.equal(developmentArtifacts.repositoryProperty, 'ghatana.media.devMavenRepository');
  assert.equal(developmentArtifacts.repositoryAuthority.class, 'owner-controlled-file-maven');
  assert.equal(developmentArtifacts.repositoryAuthority.activation, 'LOCAL_ONLY_NO_REGISTRY_ACTIVATION');
  assert.equal(developmentArtifacts.repositoryAuthority.fallbacksAllowed, false);
  assert.deepEqual(developmentArtifacts.requiredDependencyIds, [
    'shared-platform-java',
    'tools-java-runtime',
    'generic-launcher-support',
    'shared-build-conventions'
  ]);
  assert.equal(developmentArtifacts.requiredArtifacts.length, 24);
  assert.equal(developmentArtifacts.artifactPins.length, 24);
  assert.deepEqual(developmentArtifacts.blockers, []);
  const requiredIds = new Set(developmentArtifacts.requiredArtifacts.map(({ id }) => id));
  const pinnedIds = new Set(developmentArtifacts.artifactPins.map(({ id }) => id));
  const unresolvedFromPins = [...requiredIds].filter((id) => !pinnedIds.has(id)).sort();
  assert.deepEqual(developmentArtifacts.unresolvedArtifactIds, unresolvedFromPins);
  assert.deepEqual(developmentArtifacts.unresolvedArtifactIds, []);
  assert.deepEqual(developmentArtifacts.requiredArtifacts.find(({ id }) => id === 'com.ghatana:launcher-support'), {
    id: 'com.ghatana:launcher-support',
    group: 'com.ghatana',
    name: 'launcher-support',
    version: '0.0.1-dev.f6b59a8bc421a96ae538d6c4b4504e3291d77ce3',
    sourceRevision: 'f6b59a8bc421a96ae538d6c4b4504e3291d77ce3',
    producer: 'ghatana'
  });
  assert.deepEqual(developmentArtifacts.requiredArtifacts.find(({ id }) => id === 'com.ghatana.build:conventions'), {
    id: 'com.ghatana.build:conventions',
    group: 'com.ghatana.build',
    name: 'conventions',
    version: '1.0.0-dev.025fd9b403699a1960143d8fd139d60525698a40',
    sourceRevision: '025fd9b403699a1960143d8fd139d60525698a40',
    producer: 'ghatana-shared'
  });
  for (const pin of developmentArtifacts.artifactPins) {
    assert.match(pin.sourceRevision, /^[0-9a-f]{40}$/u);
    assert.ok(pin.version.endsWith(`-dev.${pin.sourceRevision}`));
    assert.deepEqual(Object.keys(pin.files).sort(), ['jar', 'module', 'pom']);
    for (const [extension, file] of Object.entries(pin.files)) {
      assert.equal(file.path, `${pin.group.replaceAll('.', '/')}/${pin.name}/${pin.version}/${pin.name}-${pin.version}.${extension}`);
      assert.match(file.sha256, /^[0-9a-f]{64}$/u);
    }
  }
  assert.equal(developmentArtifacts.authorityBoundary.includes('does not establish public publication'), true);
  assert.match(settings, /"DEV_ARTIFACT_ONLY"/u);
  assert.match(settings, /DEV_ARTIFACT_ONLY is fail-closed/u);
  assert.match(settings, /No sibling-source fallback is permitted/u);
  assert.match(settings, /sourceCompositeEnabled = mediaDependencyProfile == "DEV_SOURCE_COMPOSITE"/u);
  assert.match(settings, /val mediaInternalProjectGroups = setOf\([\s\S]*"com\.ghatana\.audio-video"[\s\S]*"com\.ghatana\.audio\.video"[\s\S]*"com\.ghatana\.media"[\s\S]*"com\.ghatana\.services"/u);
  assert.match(settings, /group !in mediaInternalProjectGroups/u);
  assert.match(settings, /ghatana\.media\.devMavenRepository/u);
  assert.match(settings, /repositoryUri\.scheme != "file"/u);
  assert.match(settings, /DEV_ARTIFACT_ONLY artifact SHA-256 mismatch/u);
  assert.match(settings, /includeGroupByRegex\("com\\\\\.ghatana/u);
  assert.match(settings, /includeModule\("com\.ghatana\.build", "conventions"\)/u);
  assert.match(settings, /useModule\("com\.ghatana\.build:conventions:\$pluginVersion"\)/u);
  assert.match(settings, /mediaDevArtifactVersions\[coordinate\]/u);
  assert.match(settings, /if \(requested\.version != pinnedVersion\) useVersion\(pinnedVersion\)/u);
  assert.doesNotMatch(settings, /ghatana\.shared\.version"\)\.orNull != sharedVersion/u);
  assert.doesNotMatch(settings, /ghatana\.tools\.version"\)\.orNull != toolsVersion/u);
  assert.doesNotMatch(settings, /mavenLocal\s*\(/u);
  assert.match(launcherBuild, /if \(artifactOnly\)\s*\{\s*implementation\("com\.ghatana:launcher-support:/u);
  assert.match(providerBuild, /if \(artifactOnly\)\s*\{\s*implementation\("com\.ghatana:launcher-support:/u);
  assert.match(launcherBuild, /implementation\(project\(":platform:java:launcher-support"\)\)/u);
  assert.match(providerBuild, /implementation\(project\(":platform:java:launcher-support"\)\)/u);
  assert.match(gradleProperties, /ghatana\.media\.dev\.shared\.version=0\.1\.0-dev\.025fd9b403699a1960143d8fd139d60525698a40/u);
  assert.match(gradleProperties, /ghatana\.media\.dev\.tools\.version=0\.1\.0-rc\.1-dev\.c8d8ada2d8c35f9ca1cf13651774e85a6748b3c8/u);
  assert.match(gradleProperties, /^ghatana\.shared\.version=0\.1\.0-SNAPSHOT$/mu);
  assert.match(gradleProperties, /^ghatana\.tools\.version=0\.1\.0-rc\.1$/mu);
  assert.match(gradleProperties, /^ghatana\.media\.dev\.launcherSupport\.version=0\.0\.1-dev\.f6b59a8bc421a96ae538d6c4b4504e3291d77ce3$/mu);
});

test('release artifact-only profile requires owner evidence and has no admitted lock entries yet', () => {
  const release = policy.profiles.RELEASE_ARTIFACT_ONLY;
  assert.equal(release.status, 'NOT_ADMITTED');
  assert.equal(release.releaseEligible, false);
  assert.deepEqual(release.requiredDependencyIds, lock.unresolvedDependencyIds);
  for (const field of ['owner', 'ownerDecisionRef', 'coordinates', 'version', 'artifactSha256', 'licenseExpression', 'licenseReportRef', 'sbomSha256', 'installedConsumerTestRef', 'sourceFree']) {
    assert.ok(release.requiredEvidence.includes(field));
  }
  assert.equal(lock.schemaVersion, 'media.release-artifact-lock.v1');
  assert.equal(lock.status, 'NOT_ADMITTED');
  assert.deepEqual(lock.artifacts, []);
  assert.match(settings, /RELEASE_ARTIFACT_ONLY is not admitted/u);
  assert.match(settings, /if \(isStandaloneBuild && sourceCompositeEnabled && "ghatana-shared" in requiredSourceBuilds\)/u);
  assert.match(settings, /if \(isStandaloneBuild && sourceCompositeEnabled && "ghatana-services" in requiredSourceBuilds\)/u);
  assert.match(settings, /if \(!ghatanaSharedPath\.isDirectory\)/u);
});

test('dependency boundaries preserve upstream ownership and toolchain version selection', () => {
  const owners = new Map(policy.dependencyBoundaries.map(({ id, owner }) => [id, owner]));
  assert.equal(owners.get('shared-platform-java'), 'ghatana-shared');
  assert.equal(owners.get('tools-java-runtime'), 'ghatana-tools');
  assert.equal(owners.get('shared-build-conventions'), 'ghatana-shared');
  assert.equal(owners.get('kernel-product-api'), 'ghatana-kernel');
  assert.ok(policy.dependencyBoundaries.filter(({ toolchainOwnsVersionSelection }) => toolchainOwnsVersionSelection)
    .every(({ owner }) => owner !== 'ghatana-media'));
  assert.equal(policy.dependencyBoundaries.find(({ id }) => id === 'lifecycle-surface-experience-pack-candidate').nativeAdmission, 'NOT_ADMITTED');
});
