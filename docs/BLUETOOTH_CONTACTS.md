# "Danh bạ qua Bluetooth" — contacts from an old phone with no app (like Honor's Bluetooth import)

Status: **IMPLEMENTED, NOT TESTED ON DEVICES.** Android receiver only.

## How it works
- The new phone (Android, this app) acts as a **PBAP client**, the Bluetooth Phone Book Access Profile that car kits use.
  - The old phone acts as the PBAP server and needs **no app**. The user pairs the two phones in system Bluetooth settings, then taps "Allow contact access" on the old phone.
  - Most Android phones, most feature phones made since Bluetooth 2.x, and iPhones expose a PBAP server.
- **Protocol:**
  1. An RFCOMM socket to SDP UUID `0x112F` (PBAP PSE). This uses the secure, bonded link.
  2. OBEX `CONNECT` with Target `796135f0-f0c5-11d8-0966-0800200c9a66`.
  3. `GET` with Name `telecom/pb.vcf` and Type `x-bt/phonebook`. App parameters: Format = vCard 2.1, MaxListCount = 65535. Continue packets are followed until Success.
  4. Then `SIM1/telecom/pb.vcf` (best effort), then `DISCONNECT`.
- The vCards are written to `files/bt-contacts/bluetooth-contacts.vcf`, a FileProvider path. They are handed to the system Contacts app with `ACTION_VIEW text/x-vcard`, the same official import flow as received contacts.
- The log records only status, error code and count, never names or numbers.
- No Bluetooth scanning is needed (pairing happens in Settings), so only `BLUETOOTH_CONNECT` is requested on Android 12+. No location permission is needed.

## Fallback (no code needed)
On the old phone: Contacts › select all › Share › Bluetooth › this phone. The system receives the `.vcf` file, and tapping it imports it. The screen explains this.

## Limits
- iPhone as the receiver: iOS has no PBAP client API for apps, so the tile is hidden on iOS.
- Some old phones never expose PBAP, or allow it only to devices that look like car kits. They fail with `BT_CONNECT_FAILED` or `BT_ACCESS_DENIED`; use the fallback.
- iPhone as the old phone: iOS usually shows a "Sync contacts" switch for the paired device. Whether iOS allows a phone (not a car kit) to read them is unverified.
- vCard 2.1 is requested for compatibility. Photos inside contacts may be dropped by some servers.

## Device test plan
1. Old Android (for example Android 8–10) → new Android 14–16: pair, allow, then check the count and import 500+ contacts. Check Vietnamese names (QUOTED-PRINTABLE UTF-8 in vCard 2.1).
2. A feature phone (Nokia/Itel) → Android.
3. iPhone → Android, with "Sync contacts" on.
4. Deny the request on the old phone: expect `BT_ACCESS_DENIED` with a hint. Move out of range mid-pull: expect `BT_LINK_LOST`.
