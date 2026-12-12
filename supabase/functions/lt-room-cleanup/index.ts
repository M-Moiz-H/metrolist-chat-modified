import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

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

  const { data: authData, error: authError } = await admin.auth.getUser(token);

  let authorized = !authError && !!authData.user;

  if (!authorized) {
    const { data: schedulerAuthorized, error: schedulerError } =
      await admin.rpc("lt_verify_cleanup_scheduler", {
        p_token: token,
      });

    authorized = !schedulerError && schedulerAuthorized === true;
  }

  if (!authorized) {
    return new Response(JSON.stringify({
      error: "Unauthorized cleanup request",
    }), {
      status: 401,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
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

    const { data: recovered, error: recoveryError } = await admin.rpc("lt_recover_orphaned_media");
    if (recoveryError) throw recoveryError;

    let completedRooms = 0;
    let removedFiles = 0;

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

    return new Response(JSON.stringify({
      success: true,
      recovered_orphans: recovered,
      completed_rooms: completedRooms,
      removed_files: removedFiles,
    }), {
      status: 200,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  } catch (error) {
    console.error("listen-together-cleanup failed", error);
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
        console.error("listen-together-cleanup lock release failed", error);
      }
    }
  }
});
