import "jsr:@supabase/functions-js/edge-runtime.d.ts";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...corsHeaders, "Content-Type": "application/json" },
  });
}

function base64Url(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}

function encodeJson(value: unknown): string {
  return base64Url(new TextEncoder().encode(JSON.stringify(value)));
}

async function signLiveKitToken(payload: Record<string, unknown>, secret: string): Promise<string> {
  const unsigned = `${encodeJson({ alg: "HS256", typ: "JWT" })}.${encodeJson(payload)}`;
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(unsigned)));
  return `${unsigned}.${base64Url(signature)}`;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "Method not allowed" }, 405);

  try {
    const authorization = req.headers.get("Authorization") ?? "";
    if (!authorization.startsWith("Bearer ")) return json({ error: "Sign-in required" }, 401);

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const publishableMap = Deno.env.get("SUPABASE_PUBLISHABLE_KEYS");
    const publishableKey = publishableMap ? JSON.parse(publishableMap).default : Deno.env.get("SUPABASE_ANON_KEY");
    const livekitUrl = Deno.env.get("LIVEKIT_URL");
    const livekitApiKey = Deno.env.get("LIVEKIT_API_KEY");
    const livekitApiSecret = Deno.env.get("LIVEKIT_API_SECRET");
    if (!supabaseUrl || !publishableKey) return json({ error: "Supabase function configuration is incomplete" }, 500);
    if (!livekitUrl || !livekitApiKey || !livekitApiSecret) {
      return json({ error: "LiveKit is not configured yet. Add LIVEKIT_URL, LIVEKIT_API_KEY, and LIVEKIT_API_SECRET to Edge Function secrets." }, 503);
    }

    const authResponse = await fetch(`${supabaseUrl}/auth/v1/user`, {
      headers: { apikey: publishableKey, Authorization: authorization },
      signal: AbortSignal.timeout(5000),
    });
    if (!authResponse.ok) return json({ error: "Invalid or expired session" }, 401);
    const user = await authResponse.json();

    const body = await req.json();
    const roomId = String(body.room_id ?? "");
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(roomId)) {
      return json({ error: "A valid Listen Together room ID is required" }, 400);
    }

    const headers = { apikey: publishableKey, Authorization: authorization };
    const activeRoomUrl = new URL(`${supabaseUrl}/rest/v1/lt_rooms`);
    activeRoomUrl.search = new URLSearchParams({ select: "id,host_id", id: `eq.${roomId}`, status: "eq.active", limit: "1" }).toString();
    const activeRoomResponse = await fetch(activeRoomUrl, {
      headers,
      signal: AbortSignal.timeout(5000),
    });
    if (!activeRoomResponse.ok) return json({ error: "Couldn't verify that the Listen Together room is active" }, 403);
    const activeRooms = await activeRoomResponse.json();
    if (!Array.isArray(activeRooms) || activeRooms.length === 0) return json({ error: "This Listen Together room is no longer active" }, 403);

    const membershipUrl = new URL(`${supabaseUrl}/rest/v1/lt_room_members`);
    membershipUrl.search = new URLSearchParams({
      select: "room_id,user_id,voice_generation",
      room_id: `eq.${roomId}`,
      user_id: `eq.${user.id}`,
      is_active: "eq.true",
      limit: "1",
    }).toString();
    const issuedAt = Math.floor(Date.now() / 1000);
    const membershipResponse = await fetch(membershipUrl, {
      headers,
      signal: AbortSignal.timeout(5000),
    });
    if (!membershipResponse.ok) {
      console.error(
        "lt-livekit-token membership lookup failed",
        membershipResponse.status,
      );
      return json({ error: "Couldn't verify room membership" }, 403);
    }
    const memberships = await membershipResponse.json();
    if (!Array.isArray(memberships) || memberships.length === 0) {
      return json({ error: "You are not an active member of this Listen Together room" }, 403);
    }

    const profileUrl = new URL(`${supabaseUrl}/rest/v1/lt_profiles`);
    profileUrl.search = new URLSearchParams({ select: "display_name,username", user_id: `eq.${user.id}`, limit: "1" }).toString();
    const profileResponse = await fetch(profileUrl, {
      headers,
      signal: AbortSignal.timeout(5000),
    });
    const profiles = profileResponse.ok ? await profileResponse.json() : [];
    const profile = Array.isArray(profiles) ? profiles[0] : null;
    const displayName = String(profile?.display_name || profile?.username || "Metrolist Guest").slice(0, 40);

    const generation = String(
      memberships[0]?.voice_generation ?? ""
    );

    if (!/^[0-9a-f-]{36}$/i.test(generation)) {
      return json({
        error: "Voice membership is unavailable",
      }, 503);
    }

    const participantIdentity = `${user.id}:${generation}`;

    membershipUrl.searchParams.set(
      "voice_generation", `eq.${generation}`
    );

    const confirmation = await fetch(membershipUrl, {
      headers,
      signal: AbortSignal.timeout(5000),
    });

    if (!confirmation.ok) {
      return json({ error: "Membership verification failed" }, 403);
    }

    const confirmed = await confirmation.json();

    if (!Array.isArray(confirmed) || confirmed.length !== 1) {
      return json({ error: "Voice membership changed" }, 403);
    }

    if (Math.floor(Date.now() / 1000) - issuedAt > 30) {
      return json({ error: "Voice request expired; retry" }, 503);
    }

    const now = issuedAt;
    const token = await signLiveKitToken({
      iss: livekitApiKey,
      sub: participantIdentity,
      name: displayName,
      nbf: now - 5,
      iat: now,
      exp: now + 5 * 60,
      video: {
        roomJoin: true,
        room: `metrolist-${roomId}`,
        canPublish: true,
        canSubscribe: true,
        canPublishData: false,
        canPublishSources: ["microphone"],
      },
    }, livekitApiSecret);

    return json({ server_url: livekitUrl, participant_token: token, room_name: `metrolist-${roomId}` });
  } catch (error) {
    console.error("lt-livekit-token request failed");
    return json({ error: "Couldn't create voice-call credentials" }, 500);
  }
});
