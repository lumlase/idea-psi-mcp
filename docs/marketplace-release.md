# Publishing to JetBrains Marketplace

This plugin is structured to satisfy JetBrains Marketplace review and automated release requirements via IntelliJ Platform Gradle Plugin 2.x.

## Pre-Submission Checklist

1. **Metadata & Icons** (`plugin/src/main/resources/META-INF/`):
   - `plugin.xml` includes `<id>`, `<name>`, `<version>`, `<vendor url="...">`, HTML `<description>`, `<change-notes>`, and explicit `since-build` / `until-build`.
   - Light & dark 40×40 SVG icons (`pluginIcon.svg`, `pluginIcon_dark.svg`) are bundled in `META-INF/`.
2. **Compatibility Verification**:
   ```bash
   cd plugin
   gradle buildPlugin verifyPlugin
   ```
   Review any internal API warnings from `verifyPlugin` before submitting to the stable (`default`) channel.
   > Note: `com.intellij.mcpServer` APIs evolved rapidly in IDEA 2026.3 (`263.*`); if Marketplace flags experimental MCP internal APIs, publish initial releases to the `eap` channel (`-PpublishChannels=eap`) while pinning `since-build` / `until-build` to the verified `263.*` line.
3. **Plugin Signing (Recommended for Marketplace)**:
   Generate an RSA signing keypair and certificate chain per [JetBrains Marketplace Plugin Signing](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html), then store these GitHub Actions secrets:
   - `JETBRAINS_PUBLISH_TOKEN` — Hub permanent token from JetBrains Marketplace profile
   - `CERTIFICATE_CHAIN` — PEM certificate chain
   - `PRIVATE_KEY` — PEM private key
   - `PRIVATE_KEY_PASSWORD` — Key passphrase (if encrypted)
4. **First-Time Manual Upload**:
   JetBrains Marketplace requires the very first version of a new plugin ID to be uploaded manually through the web portal (<https://plugins.jetbrains.com/plugin/add>) to trigger initial human review (typically 1–3 business days). You can directly download the verified `idea-psi-mcp-0.1.56.zip` from [GitHub Releases](https://github.com/lumlase/idea-psi-mcp/releases/latest) for this first upload. Once approved, subsequent tags (`git tag -a v0.1.57 -m "Release v0.1.57" && git push origin v0.1.57`) publish automatically via `.github/workflows/release.yml`.
