Written by: HENRY II · Date: 2026-12-01

# SPEC-001: Universal fast convert for casting
Date: 2026-12-01 · Written by: HENRY II · Status: agreed (owner accepted all suggested answers, 2026-12-01)

## What
Whatever file I cast, if the TV can't play it, VLC Plus switches to a TV-ready stream **within seconds**, the
same way for every file. The picture keeps playing smoothly while it converts, and I can jump forward and back
without it breaking. One pipeline for all files, instead of special code per format:
1. **Open any file**: Android's reader (MP4, MOV, MKV, WebM, TS, OGG…), VLC's reader for the rest (AVI, M2TS, odd files).
2. **Picture**: H.264/HEVC is copied exactly (no quality loss). Anything else (DivX/XviD, MPEG-2, VC-1, AV1, VP9…)
   is re-encoded live with the phone's hardware video encoder.
3. **Sound**: converted ahead of playback to AAC by the phone's audio chip; VLC for formats the phone can't decode.
4. **Jumping**: every path restarts at the new position; the converter stays a little ahead of the TV.
5. The old full conversion stays only as a last resort.

## Why
"I want a universal fix ... unique to every file that I put to cast." The TV asks for conversion "kind of random",
so I can't know in advance which files need it. X Player is "very consistent": "move forward, backward, and it
doesn't break." Today only MKV and MP4 get the fast path; AVI, TS and others take minutes.

## Done when
- [ ] Stage 1: an MP4, an MKV, a TS/M2TS and an AVI with H.264/HEVC picture all start on the TV within ~5 s of
      Convert, with sound, on the Xiaomi 15T.
- [ ] Stage 1: in each of those, jumping forward/back 15 s, 5 min and 30 min keeps playing (sound back within ~3 s).
- [ ] Stage 1: no frame drops at piece boundaries (smooth 24p) for both MP4 and MKV.
- [ ] Stage 2: a DivX/XviD AVI and an MPEG-2 file play on the TV within ~5 s via live picture re-encoding, smooth
      at the source frame rate, and jumping works the same.
- [ ] Every stage: if the fast path fails, the app falls back to the full conversion on its own (no dead end).
- [ ] The phone log (`VLCPlus/CastPerf`) says which path was used and why, for every cast.

## Not doing
- Bitmap subtitles (PGS/DVD) burned into the picture; text subtitles keep working as today.
- Surround (5.1) output to a soundbar; output stays stereo AAC (see Q4).
- HDR → SDR tone mapping when re-encoding; HDR files whose picture is copied keep their HDR.
- Casting to non-Google receivers (DLNA, AirPlay).
- Changing the "play the original first" behavior unless Q1 says so.

## Answers to my questions
- Q1 - When to switch: when the TV can't play a file, should VLC Plus switch to the fast stream **automatically**
  (no button), or keep the **Convert** button?
  -> Suggested: automatic. Try the original first; if the TV reports an error or has no sound support, switch on
  its own and show a short "Converting for TV…" note. The Convert button stays for "no sound" cases the TV
  doesn't report.
- Q2 - Re-encode quality (Stage 2, old formats only): keep the source resolution up to 1080p at high bitrate, or
  allow 4K re-encodes?
  -> Suggested: keep the source resolution up to 4K when the phone's encoder handles it in real time, otherwise
  1080p; bitrate high enough to look the same as the source (about 2× the source rate, capped at 20 Mbps).
- Q3 - Order of work: Stage 1 (any file + copied picture + sound, MKV smoothness fix included) first, released and
  tested, then Stage 2 (live picture re-encode)?
  -> Suggested: yes. Stage 1 covers nearly all modern downloads; Stage 2 only matters for old formats.
- Q4 - Sound: stereo AAC for every TV (most reliable), or 5.1 AAC when the source is 5.1?
  -> Suggested: stereo now; 5.1 later as an option if you use a soundbar or surround system.
