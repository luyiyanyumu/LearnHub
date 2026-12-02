-- Keep the previous official endpoint available to existing installations with an eligible chat profile.
-- New installs run this before chat profiles are initialized. No credentials are written or copied.
INSERT INTO app_setting (setting_key, setting_value)
SELECT 'ai.model_for_ocr_cloud', 'builtin'
WHERE NOT EXISTS (
    SELECT 1 FROM app_setting WHERE setting_key = 'ai.model_for_ocr_cloud'
)
AND EXISTS (
    SELECT 1 FROM model_profile
    WHERE (purpose IS NULL OR CAST(purpose AS BINARY) = 'chat')
      AND REGEXP_LIKE(TRIM(base_url), '^https://api[.]deepseek[.]com(:443)?(/[^?#[:space:]]*)?$', 'i')
      AND REGEXP_LIKE(TRIM(api_key), '^[!-~]{1,4096}$', 'c')
);
