CREATE TABLE probe_record (
    id BIGINT NOT NULL PRIMARY KEY,
    create_time DATETIME(6) NOT NULL,
    update_time DATETIME(6) NOT NULL,
    create_user BIGINT NOT NULL,
    update_user BIGINT NOT NULL
);
