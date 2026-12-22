CREATE TABLE recovery_alert (
    id varchar(64) PRIMARY KEY,
    service_id uuid NOT NULL REFERENCES service(id),
    started_at timestamp(6) with time zone NOT NULL,
    received_at timestamp(6) with time zone NOT NULL,
    resolved boolean NOT NULL,
    session_id uuid REFERENCES agent_session(id),
    container_name varchar(128) NOT NULL
);
CREATE INDEX idx_recovery_alert_service_time ON recovery_alert(service_id, started_at DESC);
CREATE INDEX idx_recovery_alert_session ON recovery_alert(session_id);
