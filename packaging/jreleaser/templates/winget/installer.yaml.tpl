# {{jreleaserCreationStamp}}
# yaml-language-server: $schema=https://aka.ms/winget-manifest.installer.1.28.0.schema.json

PackageIdentifier: {{wingetPackageIdentifier}}
PackageVersion: {{wingetPackageVersion}}
MinimumOSVersion: {{wingetMinimumOsVersion}}
InstallerType: {{wingetInstallerType}}
Scope: {{wingetScope}}
InstallModes:
{{#wingetInstallModes}}
  - {{.}}
{{/wingetInstallModes}}
UpgradeBehavior: {{wingetUpgradeBehavior}}
ReleaseDate: {{wingetReleaseDate}}
Installers:
  - Architecture: {{wingetInstallerArchitecture}}
    InstallerUrl: {{distributionUrl}}
    InstallerSha256: {{distributionChecksumSha256}}
    ProductCode: '{{wingetProductCode}}'
    AppsAndFeaturesEntries:
      - UpgradeCode: '{ACFA7173-D705-4632-B907-5D90A1F1CAAF}'
ManifestType: installer
ManifestVersion: 1.28.0
