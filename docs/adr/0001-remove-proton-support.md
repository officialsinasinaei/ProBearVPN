# 0001. Remove Proton VPN Support

We removed all bundled Proton VPN Free profiles, Proton OpenVPN credential storage/UI, and Proton-specific `+b:0` username/daemon heuristics, leaving TunnelBear and user-imported Custom `.ovpn`/`.zip` profiles as the only supported backends.

## Context

Proton VPN Free servers in the bundled asset catalog frequently failed to connect under Iran's restricted network conditions and required dedicated OpenVPN/IKEv2 credentials (`+b:0` suffixing) separate from standard Proton Mail logins, creating persistent user confusion and maintenance overhead.

## Considered Options

- **Keep Proton as a custom-only heuristic**: Remove the 124 bundled `.ovpn` files and UI, while retaining `+b:0` suffixing in the daemon for manually imported `.protonvpn` configs. Rejected to eliminate dead provider-specific heuristics and keep custom `.ovpn` handling uniform.
- **Full removal (chosen)**: Strip all bundled Proton profiles, `ProfileProvider.PROTON`, vault credential storage (`proton_creds`), UI surfaces, `+b:0` daemon/runtime logic, and README claims, while silently purging legacy `proton_creds` from existing user vaults on startup.

## Consequences

- Existing users upgrading with saved `proton_creds` or a Proton `selectedProfileId` will have their legacy Proton credentials purged silently on catalog load and fall back to the first available TunnelBear or Custom profile.
- Future contributors seeing the `ProBearVPN` name should not re-introduce Proton VPN Free profiles or `+b:0` suffixing without a new architectural decision.
