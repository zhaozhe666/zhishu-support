INSERT INTO role (code, name) VALUES
    ('CUSTOMER', '客户'),
    ('AGENT', '客服'),
    ('ADMIN', '管理员')
ON CONFLICT (code) DO NOTHING;
