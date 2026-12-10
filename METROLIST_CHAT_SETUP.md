# Metrolist Chat — Android guest authentication

Metrolist Chat uses Supabase anonymous authentication. The Listen Together music-room WebSocket and its existing username/join experience remain unchanged; guest authentication runs in the background when a user creates or joins a room.

## Supabase project

- Project: `Metrolist-Chat`
- Project ref: `lvcmtmuzavizbfimuthy`
- URL: `https://lvcmtmuzavizbfimuthy.supabase.co`
- Client key: Supabase publishable key (safe for Android client use; never embed a `service_role` or secret key).

## One-time dashboard setting

Before guest login can succeed, enable anonymous sign-ins:

1. Open https://supabase.com/dashboard/project/lvcmtmuzavizbfimuthy/auth/providers
2. Find the Anonymous provider / Anonymous Sign-ins setting.
3. Enable it and save.

This is an Auth provider setting and is not changed by database SQL migrations.

## Runtime behavior

- The existing Listen Together username field is reused; there is no separate registration screen.
- Anonymous sign-in is performed through Supabase Auth.
- The returned access and refresh tokens are encrypted using Android Keystore AES-GCM before being persisted in app-private preferences.
- The profile is upserted into `public.lt_profiles` using the guest user's UUID.
- Guest authentication is attempted before room creation/joining. If chat authentication is unavailable, the original music-room action still proceeds and the user sees a warning; playback sync remains independent.
- Clearing app data or reinstalling removes the locally stored guest credentials. Supabase anonymous accounts cannot be recovered on another device unless a permanent identity is later linked.

## Build status

The Android source integration is in place. A local Gradle compile could not be completed in this environment because the Gradle wrapper distribution could not be downloaded (`services.gradle.org` DNS/network unavailable). Build and device verification remain pending.


## Android chat integration milestone

- When the existing Listen Together room becomes active, Android registers the same room code in Supabase using `lt_create_room` (host) or `lt_join_room_by_code` (guest). The existing music WebSocket is not modified.
- A Chat entry point is shown while the room is active. The first Android chat panel supports text messages, message history (last 100), editing the sender's own text messages, and deleting the sender's own messages.
- While the chat panel is open, Android subscribes to Supabase Realtime over a dedicated private WebSocket channel (`realtime:lt-room:<room UUID>`) for `INSERT` events on `lt_messages`, filtered to that room. The socket now retries with capped exponential backoff, refreshes the guest JWT, sends updated access tokens, and tracks room presence. A 30-second REST refresh remains as fallback. The `lt_messages` table is enabled in the `supabase_realtime` publication.
- When the Listen Together client leaves the room, Android calls `lt_leave_room` and then invokes the deployed `lt-room-cleanup` Edge Function to process queued database and Storage cleanup. The app also attempts queued cleanup when the chat panel opens and after a message is deleted. A network-constrained WorkManager job retries cleanup with exponential backoff using the encrypted saved guest session when connectivity returns; no server-side cron is configured.
- Android resolves real sender display names from `lt_profiles`, tracks room presence, displays online names, retries the chat Realtime socket with capped exponential backoff, refreshes guest JWTs, and updates the live socket token. A 30-second REST history refresh remains as a safety net.
- Photo, locally selected GIF, and video attachments can be selected locally, uploaded to the private `lt-room-media` bucket, inserted as cleanup-tracked message rows, and displayed through short-lived signed URLs. Online GIPHY GIF and sticker search is also implemented; those messages store only GIPHY IDs and resolve media directly from GIPHY on each device.
- Voice notes can be recorded in-app using the microphone, uploaded as AAC/M4A audio, played from signed private URLs, and removed through the same cleanup queue.
- A built-in emoji sticker tray is included, and users can upload a picture from the gallery as a room sticker. Emoji stickers are rendered larger in chat; there is not yet a downloadable sticker pack or online sticker catalogue.
- Group audio calling now uses the LiveKit Android SDK and a shared SFU room named from the Listen Together room UUID. Each active room member can join/leave the same group call and mute their microphone. LiveKit Cloud provides the media routing and TURN connectivity; participants must currently tap **Group Voice** to join (automatic incoming-call ringing/invites are not yet implemented).
- A dedicated Supabase Edge Function `lt-livekit-token` is deployed with `verify_jwt=true`. It validates the Supabase guest session, checks that the caller is still an active member of the requested Listen Together room under RLS, and mints a one-hour LiveKit participant token. It never exposes the LiveKit API secret to Android.
- Required Edge Function secrets are `LIVEKIT_URL`, `LIVEKIT_API_KEY`, and `LIVEKIT_API_SECRET`. These must be configured as Supabase Edge Function secrets from the LiveKit Cloud project. The token function returns HTTP 503 until all three secrets are present. The Supabase management connection available in this session does not expose a secret-management operation, so the values cannot be written through that connection; add them in the Supabase Dashboard → Edge Functions → Secrets.
- The Android app declares a non-exported microphone foreground service and starts it only after the user initiates a group call and microphone permission is granted. It displays an ongoing notification and is stopped when the user leaves, the call fails, or the Listen Together screen is disposed. Process-death recovery still needs the call engine lifecycle moved fully into the service.
- A curated built-in emoji sticker tray, uploaded custom image stickers, and online GIPHY sticker search are available. A separate offline downloadable themed sticker pack is still outstanding. Tenor API is not used because Google sunset it on June 30, 2026. GIPHY beta keys are rate-limited to 100 API calls/hour and require visible “Powered By GIPHY” attribution. GIPHY media URLs/assets are not stored or cached; messages store only provider IDs.
- Host moderation controls and server-side scheduled cleanup remain future work.
- Room registration/chat failures do not stop the original music-room workflow. The original music playback sync WebSocket remains separate from all chat and call traffic.

## Backend verification snapshot

The connected Supabase project was queried during this milestone:

- `public.lt_messages` is present in the `supabase_realtime` publication.
- `lt-room-media` exists as a private bucket with a 50 MiB upload limit and the configured audio/image/video MIME allowlist.
- Private Realtime `SELECT` and `INSERT` policies exist for room broadcasts/presence and require the authenticated user to be an active member of the matching `lt-room:<uuid>` topic.
- The `lt-room-cleanup` Edge Function is ACTIVE and requires a valid JWT (`verify_jwt=true`).

The Supabase security advisor still reports warnings associated with anonymous guest sign-ins and intentionally callable `SECURITY DEFINER` room RPCs. These warnings were not “fixed” by weakening RLS or revoking the room RPCs; review them as part of a production security audit.


## Voice-call foreground service

The Android app declares `MetrolistVoiceCallService` as a non-exported microphone foreground service. The UI starts it only after the user initiates a group call and after microphone permission is granted. It displays an ongoing call notification and is stopped when the call ends/declines or the Listen Together room screen is disposed. Android may still stop calls under severe process/device conditions; verify on Android 13–15 devices and review microphone foreground-service restrictions for the target OS.

The call service keeps the process eligible for foreground execution while the UI is backgrounded; it does not yet make the LiveKit room independently restartable after process death. A true process-death-resilient call session still needs the LiveKit room lifecycle owned by the service itself.

The built-in sticker tray now includes a broader set of emoji reactions. Uploaded image stickers remain supported. The chat also has direct GIPHY GIF and sticker search; paste a GIPHY API key into the picker when first opened. The key is stored locally on the device. GIPHY assets are loaded directly with Coil memory/disk caching disabled; chat messages persist only the GIPHY content ID, never a media URL or copied asset. A separate offline downloadable themed sticker pack is still outstanding.


## Enable group voice and online GIF/sticker search

### LiveKit Cloud (group voice + managed media routing)

1. Use the existing LiveKit Cloud project supplied by the user (US region; project URL `wss://metrolist-ruk67vk2.livekit.cloud`).
2. In the project settings, copy the WebSocket server URL, API key, and API secret.
3. In Supabase Dashboard → Edge Functions → Secrets for project `lvcmtmuzavizbfimuthy`, add:
   - `LIVEKIT_URL` = the LiveKit project's `wss://...` server URL
   - `LIVEKIT_API_KEY` = the LiveKit API key
   - `LIVEKIT_API_SECRET` = the LiveKit API secret
4. Do not put the API secret in Android, GitHub, or this chat. The deployed `lt-livekit-token` function signs short-lived room tokens after checking the caller's active membership.

LiveKit's published Build-plan quota currently includes 5,000 WebRTC participant minutes per month, 100 concurrent participants, and 50 GB downstream transfer. The free allowance is a hard cap; new requests fail after it is exhausted. Check the dashboard for the project's live limits before wider testing.

### GIPHY (online GIFs and stickers)

1. Create a developer account and request a beta API key at https://developers.giphy.com/dashboard/.
2. The supplied beta key is prefilled as the default on this build. Open chat → **GIF / Stickers** to use it or replace it with a rotated key. The key is a client-side GIPHY key and is not a server secret.
3. The beta key is rate-limited to 100 API calls per hour and GIPHY attribution is displayed in the picker and messages. GIPHY requires direct client requests and prohibits proxying/caching its media assets.

Tenor is not used because Google sunset its API on June 30, 2026 and stopped accepting new API integrations in January 2026.
