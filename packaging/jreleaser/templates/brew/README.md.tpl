# Homebrew tap of Anjunar

[JCommander]({{projectLinkHomepage}}), a two-panel file manager, for Macs with Apple Silicon and Intel:

```sh
brew install --cask anjunar/tap/jcommander
```

It is not notarized by Apple, so macOS blocks its first start. To allow it:

```sh
xattr -dr com.apple.quarantine /Applications/JCommander.app
```

JReleaser writes this repository when a release is published.
