-- 兼容框架 7.1.3 schema；保留微秒，避免秒级取整将刚签发的 issued_at 推到未来。
-- MySQL JDBC 必须启用 preserveInstants=true，并将连接与会话时区设为 UTC。
CREATE TABLE oauth2_authorization (
    id varchar(100) NOT NULL,
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorization_grant_type varchar(100) NOT NULL,
    authorized_scopes varchar(1000) DEFAULT NULL,
    attributes blob DEFAULT NULL,
    state varchar(500) DEFAULT NULL,
    authorization_code_value blob DEFAULT NULL,
    authorization_code_issued_at timestamp(6) DEFAULT NULL,
    authorization_code_expires_at timestamp(6) DEFAULT NULL,
    authorization_code_metadata blob DEFAULT NULL,
    access_token_value blob DEFAULT NULL,
    access_token_issued_at timestamp(6) DEFAULT NULL,
    access_token_expires_at timestamp(6) DEFAULT NULL,
    access_token_metadata blob DEFAULT NULL,
    access_token_type varchar(100) DEFAULT NULL,
    access_token_scopes varchar(1000) DEFAULT NULL,
    oidc_id_token_value blob DEFAULT NULL,
    oidc_id_token_issued_at timestamp(6) DEFAULT NULL,
    oidc_id_token_expires_at timestamp(6) DEFAULT NULL,
    oidc_id_token_metadata blob DEFAULT NULL,
    refresh_token_value blob DEFAULT NULL,
    refresh_token_issued_at timestamp(6) DEFAULT NULL,
    refresh_token_expires_at timestamp(6) DEFAULT NULL,
    refresh_token_metadata blob DEFAULT NULL,
    user_code_value blob DEFAULT NULL,
    user_code_issued_at timestamp(6) DEFAULT NULL,
    user_code_expires_at timestamp(6) DEFAULT NULL,
    user_code_metadata blob DEFAULT NULL,
    device_code_value blob DEFAULT NULL,
    device_code_issued_at timestamp(6) DEFAULT NULL,
    device_code_expires_at timestamp(6) DEFAULT NULL,
    device_code_metadata blob DEFAULT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB;

-- 历史仅保留摘要；OAuth2Authorization 行是唯一授权实体和并发锁。
CREATE TABLE workbench_refresh_history (
    token_digest char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    authorization_id varchar(100) NOT NULL,
    PRIMARY KEY (token_digest),
    KEY idx_workbench_refresh_authorization (authorization_id),
    CONSTRAINT fk_workbench_refresh_authorization FOREIGN KEY (authorization_id)
        REFERENCES oauth2_authorization (id) ON DELETE CASCADE
) ENGINE=InnoDB;