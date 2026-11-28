# Virtual Hosts Reader v1.1 (No Root)

Android VPN-based hosts reader. It fetches a hosts-format text file over HTTPS and applies host mappings through a local Android `VpnService`; it does not modify `/system/etc/hosts` and does not require root.

## Default hosts URL

`https://raw.githubusercontent.com/yukashiii/VHosts/refs/heads/main/hosts`

The URL is prefilled in the app. You can replace it in the URL field. Use **Refresh Hosts** to fetch an updated file while the VPN is active.

## Build with GitHub Actions

1. Upload the contents of this project to the root of a GitHub repository (not the ZIP itself).
2. Open **Actions** and enable workflows if prompted.
3. Run **Build Android APK**, or push a commit to `main`/`master`.
4. Download the `VirtualHostsReader-debug` artifact from the completed workflow.

The workflow uses JDK 17 and Gradle 8.9. Java and Kotlin compilation targets are both set to JVM 17.

## Hosts file behavior

- Supports IPv4 addresses (A records) and IPv6 addresses (AAAA records), including `127.0.0.1` and `::1` mappings.
- Reads standard hosts lines: `IP domain [alias ...]`.
- Hosts entries are used for A/AAAA lookups. Unmapped domains are forwarded to public DNS resolvers 1.1.1.1 and 8.8.8.8 over UDP/53.
- The app reports how many distinct domain names were loaded and exposes a Refresh Hosts button.

## Limitations and privacy

- This is an experimental starter project, not a production-hardened DNS/VPN implementation. Test on the target Android device before relying on it.
- DNS upstream queries for domains not in the hosts file are sent unencrypted to Cloudflare (1.1.1.1) or Google (8.8.8.8) over UDP/53. Review this privacy trade-off.
- The tunnel currently intercepts IPv4 UDP DNS traffic only. It answers both A and AAAA record questions carried over that IPv4 DNS transport. IPv6 transport DNS, TCP DNS, DNSSEC validation, EDNS edge cases, and fragmented packets are not fully supported.
- Apps using their own DNS-over-HTTPS/DoT, hard-coded IPs, or private DNS settings may bypass the hosts mappings.
- Android permits only one active VPN service per user/profile.
- The app does not modify the Android system hosts file.
