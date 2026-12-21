# {{jreleaserCreationStamp}}
cask "{{brewCaskName}}" do
  arch arm: "arm64", intel: "x64"

  version "{{projectVersion}}"
  sha256 arm:   "{{distributionChecksumSha256}}",
         intel: "{{ Env.DMG_X64_SHA256 }}"

  url "{{projectLinkHomepage}}/releases/download/v#{version}/JCommander-#{version}-#{arch}.dmg"
  name "{{brewCaskDisplayName}}"
  desc "{{projectDescription}}"
  homepage "{{projectLinkHomepage}}"

  livecheck do
    url :url
    strategy :github_latest
  end

  depends_on macos: :big_sur

  app "{{brewCaskApp}}"

  zap trash: "~/Library/Application Support/JCommander"

  caveats <<~EOS
    JCommander is not notarized by Apple, so macOS blocks its first start. To allow it:
      xattr -dr com.apple.quarantine "#{appdir}/JCommander.app"
  EOS
end
