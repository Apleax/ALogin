CREATE TABLE data_version
(
    id      INTEGER NOT NULL CHECK (id = 1),
    version INTEGER NOT NULL,
    CONSTRAINT pk_data_version PRIMARY KEY (id)
);
