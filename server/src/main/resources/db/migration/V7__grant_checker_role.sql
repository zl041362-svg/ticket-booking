ALTER TABLE accounts
    DROP CHECK ck_accounts_role,
    ADD CONSTRAINT ck_accounts_role CHECK (role IN ('TOURIST', 'ADMIN', 'CHECKER'));

CREATE TABLE attraction_checker_grants (
    id BIGINT NOT NULL AUTO_INCREMENT,
    account_id BIGINT NOT NULL,
    attraction_id BIGINT NOT NULL,
    granted_by_account_id BIGINT NOT NULL,
    granted_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_checker_grants_scope UNIQUE (account_id, attraction_id),
    CONSTRAINT fk_checker_grants_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_checker_grants_attraction FOREIGN KEY (attraction_id) REFERENCES attractions (id),
    CONSTRAINT fk_checker_grants_grantor FOREIGN KEY (granted_by_account_id) REFERENCES accounts (id)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;
