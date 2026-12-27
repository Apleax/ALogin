CREATE TABLE data_version
(
    id      TINYINT NOT NULL,
    version INT     NOT NULL,
    CONSTRAINT pk_data_version PRIMARY KEY (id),
    CONSTRAINT ck_data_version_single_row CHECK (id = 1)
);
