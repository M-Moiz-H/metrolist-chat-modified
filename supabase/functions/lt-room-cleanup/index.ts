import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};


async function evictVoiceParticipant(
  roomId: string,
  identity: string,
): Promise<boolean> {
  const server = Deno.env.get("LIVEKIT_URL");
  const apiKey = Deno.env.get("LIVEKIT_API_KEY");
  const secret = Deno.env.get("LIVEKIT_API_SECRET");

  if (!server || !apiKey || !secret) return false;

  const room = `metrolist-${roomId}`;

  function encode(bytes: Uint8Array): string {
    let binary = "";
    for (const byte of bytes) {
      binary += String.fromCharCode(byte);
    }
    return btoa(binary)
      .replace(/=/g, "")
      .replace(/\+/g, "-")
      .replace(/\//g, "_");
  }

  const encoder = new TextEncoder();
  const now = Math.floor(Date.now() / 1000);

  const header = encode(encoder.encode(JSON.stringify({
    alg: "HS256",
    typ: "JWT",
  })));

  const payload = encode(encoder.encode(JSON.stringify({
    iss: apiKey,
    nbf: now - 5,
    exp: now + 60,
    video: {
      roomAdmin: true,
      room,
    },
  })));

  const unsigned = `${header}.${payload}`;

  const key = await crypto.subtle.importKey(
    "raw",
    encoder.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );

  const signature = await crypto.subtle.sign(
    "HMAC",
    key,
    encoder.encode(unsigned),
  );

  const token =
    `${unsigned}.${encode(new Uint8Array(signature))}`;

  const endpoint = new URL(server);
  if (endpoint.protocol === "wss:") {
    endpoint.protocol = "https:";
  }

  if (endpoint.protocol !== "https:") {
    return false;
  }

  endpoint.pathname =
    "/twirp/livekit.RoomService/RemoveParticipant";
  endpoint.search = "";
  endpoint.hash = "";

  const response = await fetch(endpoint, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ room, identity }),
    signal: AbortSignal.timeout(5000),
  });

  if (response.ok) return true;

  if (response.status === 404) {
    const result = await response.json().catch(() => null);
    return result?.code === "not_found";
  }

  return false;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return new Response(JSON.stringify({ error: "Method not allowed" }), {
      status: 405,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  const url = Deno.env.get("SUPABASE_URL");
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if (!url || !serviceKey) {
    return new Response(JSON.stringify({ error: "Server configuration missing" }), {
      status: 500,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  const admin = createClient(url, serviceKey, {
    auth: { persistSession: false, autoRefreshToken: false },
  });

  const authorization = req.headers.get("Authorization");
  const token = authorization?.match(/^Bearer\s+(.+)$/i)?.[1];
  if (!token) {
    return new Response(JSON.stringify({ error: "A valid user session is required" }), {
      status: 401,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  let authorized = false;

  if (/^[a-f0-9]{64}$/.test(token)) {
    const { data, error } = await admin.rpc(
      "lt_verify_cleanup_scheduler",
      { p_token: token },
    );
    authorized = !error && data === true;
  } else {
    const { data, error } = await admin.auth.getUser(token);
    authorized = !error && !!data.user;
  }

  if (!authorized) {
    return new Response(JSON.stringify({
      error: "Unauthorized cleanup request",
    }), {
      status: 401,
      headers: {
        ...corsHeaders,
        "Content-Type": "application/json",
      },
    });
  }

  const lockToken = crypto.randomUUID();
  let lockAcquired = false;

  try {
    const { data: acquired, error: lockError } = await admin.rpc(
      "lt_acquire_cleanup_lock",
      { p_lock_token: lockToken },
    );
    if (lockError) throw lockError;

    if (acquired !== true) {
      return new Response(JSON.stringify({
        success: true,
        skipped: true,
        reason: "cleanup_already_running_or_throttled",
      }), {
        status: 202,
        headers: { ...corsHeaders, "Content-Type": "application/json", "Retry-After": "15" },
      });
    }
    lockAcquired = true;

    // Process voice eviction before storage cleanup.
    // Storage failures must not starve pending voice evictions.
    const failedPhases: string[] = [];
    let voiceAttempts = 0;
    let voiceFailures = 0;
    let recovered = 0;
    let completedRooms = 0;
    let removedFiles = 0;

    try {

      const { data: evictions, error: evictionError } =
        await admin.rpc("lt_get_voice_eviction_batch");

      if (evictionError) {
        console.error("Voice eviction queue unavailable");
        voiceFailures += 1;
      } else {
        const deadline = Date.now() + 15000;

        for (const item of evictions ?? []) {
          if (Date.now() >= deadline) break;

          let removed = false;

          try {
            removed = await evictVoiceParticipant(
              item.room_id,
              item.participant_identity,
            );
          } catch {
            removed = false;
          }

          voiceAttempts += 1;
          if (!removed) voiceFailures += 1;

          const { error } = await admin.rpc(
            "lt_record_voice_eviction_attempt",
            {
              p_room_id: item.room_id,
              p_identity: item.participant_identity,
              p_success: removed,
            },
          );

          if (error) {
            console.error("Voice eviction acknowledgement failed");
            voiceFailures += 1;
          }
        }
      }
    } catch {
      failedPhases.push("voice_eviction");
      console.error("Cleanup phase failed: voice_eviction");
    }

    try {
      const { data: recoveredCount, error: recoveryError } = await admin.rpc("lt_recover_orphaned_media");
      if (recoveryError) throw recoveryError;
      recovered = Number(recoveredCount ?? 0);
    } catch {
      failedPhases.push("orphan_recovery");
      console.error("Cleanup phase failed: orphan_recovery");
    }

    try {
      const { data: rooms, error: roomError } =
        await admin.rpc("lt_get_cleanup_batch");
      if (roomError) throw roomError;

      for (const room of rooms ?? []) {
        if (room.storage_path) {
          if (room.bucket_id !== "lt-room-media") {
            throw new Error("Unexpected room cleanup bucket");
          }
          const { error } = await admin.storage
            .from(room.bucket_id).remove([room.storage_path]);
          if (error) throw error;
          removedFiles += 1;
        }

        const { error } = await admin.rpc("lt_complete_room_cleanup", {
          p_room_id: room.room_id,
        });
        if (error) throw error;
        completedRooms += 1;
      }
    } catch {
      failedPhases.push("room_cleanup");
      console.error("Cleanup phase failed: room_cleanup");
    }

    try {
      const { data: media, error: mediaError } =
        await admin.rpc("lt_get_media_cleanup_batch");
      if (mediaError) throw mediaError;

      const groups = new Map<string, { ids: string[]; paths: string[] }>();
      for (const item of media ?? []) {
        if (item.bucket_id !== "lt-room-media") {
          throw new Error("Unexpected media cleanup bucket");
        }
        const group = groups.get(item.bucket_id) ?? { ids: [], paths: [] };
        group.ids.push(String(item.id));
        group.paths.push(String(item.storage_path));
        groups.set(item.bucket_id, group);
      }

      for (const [bucket, group] of groups) {
        const { error } = await admin.storage.from(bucket).remove(group.paths);
        if (error) throw error;
        removedFiles += group.paths.length;

        for (const id of group.ids) {
          const { error: completeError } = await admin.rpc(
            "lt_complete_media_cleanup", { p_id: id },
          );
          if (completeError) throw completeError;
        }
      }
    } catch {
      failedPhases.push("media_cleanup");
      console.error("Cleanup phase failed: media_cleanup");
    }

    return new Response(JSON.stringify({
      success: failedPhases.length === 0 && voiceFailures === 0,
      failed_phases: failedPhases,
      recovered_orphans: recovered,
      completed_rooms: completedRooms,
      removed_files: removedFiles,
      voice_eviction_attempts: voiceAttempts,
      voice_eviction_failures: voiceFailures,
    }), {
      status: failedPhases.length === 0 && voiceFailures === 0 ? 200 : 503,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  } catch (error) {
    console.error("listen-together-cleanup failed");
    return new Response(JSON.stringify({
      error: "Cleanup failed; queued items remain for retry",
    }), {
      status: 500,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  } finally {
    if (lockAcquired) {
      const { error } = await admin.rpc("lt_release_cleanup_lock", {
        p_lock_token: lockToken,
      });
      if (error) {
        console.error("listen-together-cleanup lock release failed");
      }
    }
  }
});
