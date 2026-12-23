# YapYap TURN

A TURN server (coturn). YapYap devices connect to each other directly for calls and large files; where their routers do
not allow that, they can meet at this server instead.

You need a fixed public IPv4 address. Before you start, know that every member of your network will be able to read the
address and the password: devices must reach the server directly, so its address cannot be hidden from them. They stay in
the network's history even if you take the server away later.

## Setting it up

1. On your router, forward these to Home Assistant's address in your network, which must be a fixed one too:
    - port `3478`, TCP and UDP
    - ports `49152` to `49300`, UDP
2. In the **Configuration** tab, enter your public IP address and a password (at least 12 letters, digits, dots, dashes
   or underscores), and start the add-on.
3. To check it, open <https://webrtc.github.io/samples/src/content/peerconnection/trickle-ice/> on a phone that uses
   mobile data. Enter `turn:YOUR_IP:3478`, the username and the password, and gather candidates: a line of the type
   `relay` means it works.
4. In the **YapYap relay** add-on's configuration, enter the same address, username and password, and restart it. Your
   network's devices then use the server on their own. YapYap lists it under Settings → Advanced.

A device in your own home reaches the server through the public address, so the router must support that (NAT loopback).

## What it can reach

The server passes on UDP between YapYap devices. It refuses to connect to other devices in your home network; the one
address there it allows is Home Assistant's own, which a call relayed for both sides needs.
