## Summary

<!-- Describe what changed and why. Link related issues if applicable (e.g. Fixes #123). -->

## Type of Change

- [ ] Bug fix
- [ ] New feature
- [ ] Breaking change (changes existing protocol/MCP contract, config format, or upgrade compatibility)
- [ ] Documentation update
- [ ] CI / build / tooling

## Breaking Changes

<!-- If this PR introduces breaking changes, describe the impact and migration / upgrade steps. Otherwise write "None". -->

## Testing

Check all validations you ran locally (leave unchecked items that were not run):

### Bridge (Node.js)
- [ ] `npm run check`
- [ ] `npm test`
- [ ] `npm run build`
- [ ] `npm run package:binary && node scripts/smoke-binary.mjs`
- [ ] `docker build -t phone-bridge:local . && node scripts/smoke-container.mjs phone-bridge:local`

### Android
- [ ] `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :demo:assembleDebug`
- [ ] `./gradlew :app:lintRelease :app:assembleRelease`
- [ ] Emulator E2E (`npm run test:android -- emulator-5554` or targeted `am instrument`)
- [ ] Physical device verification (please specify device model & OS/ROM below)

**Test environment**:
<!-- e.g., Ubuntu 24.04, Node 22.x, Android Emulator API 35 / Pixel / ROM version -->

## Checklist

- [ ] Changes stay focused and follow [CONTRIBUTING.md](CONTRIBUTING.md) and `.editorconfig`
- [ ] No version bumps (`package.json`, `android/app/build.gradle.kts`) or secrets/local configs included
- [ ] Security boundaries preserved (default-deny, `FLAG_SECURE`, sensitive-window checks, no sensitive data logged/persisted)
- [ ] Tests added or updated for behavior changes
- [ ] Both English and Simplified Chinese docs (`docs/*-EN.md`, `docs/*.md`) and/or Android strings (`values/`, `values-en/`) updated if applicable
