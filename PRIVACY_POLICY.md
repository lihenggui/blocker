**Privacy Policy**

Mercury Li built the Blocker app as a free, open-source application. This app is provided at no cost and is intended for use as is.

This page explains how Blocker handles data on your device.

**No Telemetry or Third-Party Tracking SDKs**

Blocker does **not** include any proprietary analytics, advertising, or crash-reporting SDKs (such as Google Play Services, Firebase Analytics, or Firebase Crashlytics). Blocker does not collect, transmit, or share usage statistics, device identifiers, or personal information with the developer or any third party.

**Local Diagnostic and Crash Logs**

To help troubleshoot issues, Blocker writes runtime logs and fatal crash reports locally to its private app storage directory (`files/logs`). These logs may contain app version, Android version, device model, stack traces, and diagnostic messages from Blocker operations.

*   **Local only**: Logs stay on your device and are never uploaded automatically.
*   **Retention**: Runtime logs and crash reports are automatically pruned after 7 days, and file sizes and crash report counts are bounded locally.
*   **Backup exclusion**: The local `logs` directory is excluded from Android Auto Backup (cloud backup) and device-to-device transfer.
*   **Explicit user export**: Logs (along with recent Android system `ApplicationExitInfo` summaries on Android 11+ and native crash tombstones on Android 12+) are packaged into a ZIP archive **only** when you explicitly tap **Export error log** in Settings and choose where to save or share it.

**Network Requests**

Blocker operates locally on your device. Network access is used only to download or update the open-source general rule catalog from the provider you configure (such as GitHub or GitLab) or when you explicitly open external links (such as documentation or issue trackers). Those third-party services are governed by their own privacy policies.

**Links to Other Sites**

Blocker may contain links to external sites (for example, the project repository or documentation). If you open a third-party link, you will be directed to that site, which is not operated by the developer. Please review the privacy policy of any external website you visit.

**Changes to This Privacy Policy**

This Privacy Policy may be updated from time to time as the app evolves. Any changes will be published on this page.

**Contact Us**

If you have any questions or suggestions about this Privacy Policy, please contact mercuryleee@gmail.com or open an issue on the Blocker repository.
