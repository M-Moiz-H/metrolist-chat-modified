ALTER TABLE public.lt_messages
DROP CONSTRAINT IF EXISTS lt_messages_payload_check;

ALTER TABLE public.lt_messages
ADD CONSTRAINT lt_messages_payload_check
CHECK (
    (
        message_type = 'text'
        AND body IS NOT NULL
        AND length(body) BETWEEN 1 AND 5000
        AND storage_path IS NULL
    )
    OR
    (
        message_type IN ('voice', 'image', 'video')
        AND storage_path IS NOT NULL
        AND body IS NULL
    )
    OR
    (
        message_type IN ('gif', 'sticker')
        AND (
            (
                storage_path IS NOT NULL
                AND body IS NULL
            )
            OR
            (
                storage_path IS NULL
                AND body ~ '^giphy:[A-Za-z0-9]{3,80}$'
            )
        )
    )
);
