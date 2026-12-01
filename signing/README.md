Test-build signing key for the S23 Ultra Camera app (`com.dennis.s23camera`).

GitHub Actions signs builds with it when the four `SIGNING_*` repository secrets are not set, so
each test APK installs over the last one (debug builds got a new random key every run). The
password (`s23cameratest`) is public, so never use this key for a Play Store release or any other
app. Adding the `SIGNING_*` secrets switches CI to your private key; that needs one uninstall.
