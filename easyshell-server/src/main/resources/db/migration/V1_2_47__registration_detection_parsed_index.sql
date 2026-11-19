-- Registration detection polls unparsed rows every few seconds.
CREATE INDEX idx_registration_detection_parsed ON host_registration_detection(parsed_at);
