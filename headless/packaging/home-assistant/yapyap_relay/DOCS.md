# YapYap relay

An always-on device of your YapYap account that stores and forwards messages for the network while phones and
computers are offline. It has no screen of its own: everything it says goes to this add-on's **Log** tab.

## Adding it to your account

1. Start the add-on and open its **Log** tab. On its first start it prints an invite: a QR code and the same invite as
   text.
2. In YapYap on one of your devices, add a device to your account and scan the QR (or paste the text).
3. The log shows the onboarding finishing. The relay now appears among your account's devices.

If the invite expires before it is used, the relay resets itself and prints a new one.

## Settings

The relay reads `userSettings.toml` in `/data/relay` (the add-on's own storage). The relay storage pledge
(`relayStoragePledgeBytes`) says how much space the network may use on this device.

If you run a STUN or TURN server (coturn, for example), the relay can offer it to the whole network for calls and
direct links:

```toml
[Services]
iceServerUrls = "turn:turn.example.org:3478 stun:turn.example.org:3478"
iceServerUsername = "yapyap"
iceServerCredential = "the-turn-password"
```

Every member of the network can read these, as a TURN server's users must.

## What it keeps

`/data/relay` holds the encrypted database and the Tor state; `/data/keys/keyring` holds the device's keys. Both are
in Home Assistant backups of this add-on: anyone with such a backup has the relay's keys.
