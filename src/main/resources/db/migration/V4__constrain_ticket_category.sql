ALTER TABLE ticket ADD COLUMN category_custom_name VARCHAR(100);

-- 使用 Unicode White_Space（与创建接口一致）；记录首个异常工单 ID，整次迁移回滚。
DO $$
DECLARE
    invalid_ticket_id BIGINT;
BEGIN
    SELECT id INTO invalid_ticket_id
    FROM ticket
    WHERE btrim(category, U&'\0009\000A\000B\000C\000D\0020\0085\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000') = ''
    ORDER BY id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'V4: blank legacy category for ticket id %', invalid_ticket_id
            USING HINT = 'Review the original ticket and correct its category before retrying the migration.';
    END IF;
END $$;

UPDATE ticket
SET category_custom_name = category, category = 'OTHER';

ALTER TABLE ticket
    ADD CONSTRAINT ck_ticket_category CHECK (category IN (
        'ACCOUNT_LOGIN', 'ACCESS_PERMISSION', 'FUNCTIONAL_ISSUE', 'USAGE_QUESTION', 'SUGGESTION_FEEDBACK', 'OTHER'
    )),
    ADD CONSTRAINT ck_ticket_category_custom_name CHECK (
        (category = 'OTHER' AND category_custom_name IS NOT NULL AND
            btrim(category_custom_name, U&'\0009\000A\000B\000C\000D\0020\0085\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000') <> '')
        OR (category <> 'OTHER' AND category_custom_name IS NULL)
    );
