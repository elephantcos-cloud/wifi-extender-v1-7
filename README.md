# Wi-Fi Extender

- **Extender tab** (middle phone): stays connected to the router's Wi-Fi, opens a Wi-Fi Direct group and shows a QR code.
- **Connect tab** (other phone): scan the QR code. The app joins the Wi-Fi and starts a VPN, so every app works.

## Build (release APK)

GitHub Actions (`.github/workflows/build.yml`) builds a signed **release** APK → download it from the run's Artifacts.

Without setup, each build is signed with a one-off key, so uninstall the old app before installing a new build.
To keep one key (so updates install over the old app), create it once and add four repository secrets:

    keytool -genkeypair -keystore release.jks -alias extender -keyalg RSA -keysize 2048 -validity 10000
    base64 -w0 release.jks        # paste this output as the KEYSTORE_BASE64 secret

Secrets: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` (Settings → Secrets and variables → Actions).
Keep `release.jks` private and backed up; never commit it.
