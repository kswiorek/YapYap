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

The **Configuration** tab has the relay's settings, and all of them may be left out. Restart the add-on to apply a
change.

- **Relay storage:** the space the network may use on this device.
- **Network policy file:** only to follow another policy file than your network's.
- **TURN server:** its address, username and password. The relay offers it to the whole network for calls and direct
  links. The **YapYap TURN** add-on in this repository is one; its documentation says how to set it up. Every member of
  the network can read all three.
- **Firebase:** lets the relay wake phones with push notifications. Both fields take the whole content of a file from
  the Firebase console, so open the file, copy everything and paste it. In the console, create a project, add an
  Android app with the package name `org.yapyap` and download its `google-services.json`. Then, under **Project
  settings**, **Service accounts**, generate a new private key. The relay checks the key with Google when it starts, and
  the **Log** tab says "The push gateway's key works", or why not. Clearing both fields turns it off, and so
  does a field with something wrong in it, which the **Log** tab says at the start. Without them the relay
  still wakes phones that use UnifiedPush.

The add-on writes the relay's `userSettings.toml` and `services.toml` from these at every start, so changes made in those
files are lost.

## Is it working?

From version 0.4.1, the **Log** tab has a line for each message the relay takes for another device ("Holding a message
for another device") and one when that device has it ("Delivered a held message to its device"). To see both, send a message to
someone whose devices are all offline, and wait for one to come online. A network with several relays may use another
one.

## What it keeps

`/data/relay` holds the encrypted database and the Tor state; `/data/keys/keyring` holds the device's keys. Both are
in Home Assistant backups of this add-on: anyone with such a backup has the relay's keys, and the Firebase key if you
set one.
