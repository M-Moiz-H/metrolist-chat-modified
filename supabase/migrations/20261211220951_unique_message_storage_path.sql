CREATE UNIQUE INDEX lt_messages_unique_storage_path
ON public.lt_messages (storage_path)
WHERE storage_path IS NOT NULL;
