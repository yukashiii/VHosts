# Virtual Hosts Reader (No Root)

A minimal Android VPN-based hosts reader. It downloads a hosts-format text file over HTTPS and applies IPv4 A-record mappings through a local Android `VpnService`. It does **not** modify `/system/etc/hosts` and does not require root.

## Build with GitHub Actions

1. Create a new GitHub repository.
2. Upload the contents of this project to the repository root.
3. Open **Actions** and enable workflows if GitHub asks.
4. Run **Build Android APK** manually, or push to `main`/`master`.
5. Download the `VirtualHostsReader-debug` artifact from the completed workflow.

## Use

1. Install the APK on Android.
2. Open the app and enter a trusted HTTPS URL containing hosts-format lines, for example:
   `https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts`
3. Tap **Aktifkan VPN & muat hosts** and approve Android's VPN permission dialog.
4. Tap **Matikan VPN** to stop.

## Important technical limitations

- This is a starter implementation, not a production-hardened VPN/DNS client.
- It currently handles IPv4 UDP DNS queries and A records. IPv6 DNS, TCP DNS, EDNS corner cases, DNSSEC validation, and advanced DNS packet handling are not fully implemented.
- Apps using their own DNS-over-HTTPS/DoT, hard-coded IPs, or IPv6 paths may bypass the hosts mapping.
- Android permits only one active VPN service per user/profile.
- Unknown names are forwarded to Cloudflare DNS over HTTPS. Review the DNS provider and privacy implications before use.
- Use only hosts URLs you trust. A malicious or oversized list can degrade performance.
- This starter uses a VPN route for DNS interception. Test on your target Android versions before relying on it.
- The forwarding implementation is intentionally minimal; a production release should use a tested DNS library, protect the DoH socket correctly, add foreground-service notification handling for modern Android, and include robust packet validation.

## Project structure

- `app/src/main/java/.../MainActivity.kt` — simple URL input and VPN controls
- `HostsVpnService.kt` — hosts download, VPN tunnel and DNS handling
- `.github/workflows/android.yml` — GitHub Actions APK build
