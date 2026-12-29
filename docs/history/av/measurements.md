# What video and voice cost: the measurements

December 2026. The rules they led to are in [`av/design.md`](../../modules/av/design.md) §9.

## A limited video

On the desktop, in one process: a synthetic 1080p visual novel, `DETAIL`, in megabytes an hour on the viewer's line, both ways,
with IP and UDP headers.

| Sent                          | AV1, NVENC | VP9, software | Moving all the time (AV1 / VP9) |
|-------------------------------|------------|---------------|---------------------------------|
| 1080p, 30 fps, no limit       | 1570       | 150           | 1580 / 1720                     |
| 720p, 5 fps, no bitrate limit | 670        | not measured  | not measured                    |
| 1080p, 30 fps, 200 kbit/s     | 52         | not measured  | 102 / 101                       |
| 720p, 10 fps, 200 kbit/s      | 54         | 70            | 90 / 100                        |
| 720p, 5 fps, 100 kbit/s       | 47         | 51            | 49 / 52                         |
| 360p, 5 fps, 100 kbit/s       | 47         | 48            | not measured                    |

So the settings label a bitrate with the most it came to (100 kbit/s: about 50 MB an hour). A low bitrate at the full size and
frame rate is blocky after a scene change, and a software encoder drops to a few frames a second; a smaller size and 5 to 10 fps
keep it sharp at the same cost. A `DETAIL` share costs at least about 47 MB an hour: libwebrtc pads screen content to 100 kbit/s.

## A screen that stands still

With every frame encoded, a picture nobody touches cost 80 MB an hour as `DETAIL` (`MOTION`: 40), without frames about 1.

A low bitrate takes up to 25 s to get a picture sharp. The first change after a pause sends the whole picture: for one changed
line of a 1080p share 500 to 620 kB instead of about 180, sharp after 2 to 8 s instead of 1 to 2 (at 200 kbit/s: 270 kB, and over
10 s), which is what about 30 s of a still picture cost.

`MOTION` at 1080p, 4 Mbps, one changed line (still: megabytes an hour on the line, both ways; change: sent in the 2 s after it):

| Codec          | Still, repeated | Still, no frames | Change, repeated | Change, no frames |
|----------------|-----------------|------------------|------------------|-------------------|
| AV1, NVENC     | 1.3             | 0.7              | 60 kB            | 430 kB            |
| H.264, NVENC   | 1.3             | 0.7              | 105 kB           | 600 kB            |
| VP9, VA-API    | 1.9             | 0.7              | 150 to 500 kB    | 420 to 490 kB     |
| VP8, software  | 14              | 0.7              | 290 kB           | 640 kB            |

A repeated picture of a `DETAIL` share costs 50 MB an hour, since libwebrtc pads screen content for 2 s after every frame.

**Dropped: `DETAIL` in libwebrtc's video mode** (hinted `motion`, still keeping resolution). It ends the padding, and the pictures
are as sharp from a GPU encoder, but only screen content probes for bandwidth while little is sent. After a connection had
narrowed to 300 kbit/s and opened again, a share in video mode was still held to about 300 kbit/s 15 s later and its next page was
blurry for over 8 s; as screen content it was back over 5 Mbps and sharp within 1 to 2 s (AV1 and H.264 on NVENC, twice each).
Software encoders also lose sharpness or frames in video mode, or send several times as much (AV1, VP8).

## Voice

A silent microphone costs 23.5 MB an hour on the listener's line, headers included, and 2.7 with `usedtx`; speech stays about 30.
With `usedtx` Opus took the quiet end of piano notes (below about -55 dB) for silence.

Speech that never stops, on the listener's line both ways with headers. How easy it is to understand is the STOI score of
synthetic voices against the original (1 is the same; speech over 0.9 is commonly taken as fully understood):

| Setting | Opus               | MB an hour | STOI  |
|---------|--------------------|------------|-------|
| Full    | 32 kbit/s, 20 ms   | 32         | 0.994 |
| Less    | 16 kbit/s, 60 ms   | 15         | 0.967 |
| Least   | 8 kbit/s, 60 ms    | 12         | 0.956 |
| (none)  | 6 kbit/s, 60 ms    | not measured | 0.909 |

## The least a video needs

A VP8 video held to 1 bit/s sent no frame at all; libwebrtc's own least is 30 kbit/s.
