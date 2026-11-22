package ws

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"unicode/utf8"
)

const (
	// resultFramePrefix is deliberately not "[" or "{": the server's
	// SensitiveDataFilter masks a line that starts with JSON punctuation and
	// fails to parse. The result frame must never become "***".
	resultFramePrefix = "H2_RESULT "

	// maxResultPayloadBytes bounds the result object, including evidence.
	maxResultPayloadBytes = 64 * 1024

	// maxResultTailBytes keeps enough raw lines to find a frame printed at the
	// very end even when the 900 KiB terminal output was truncated.
	maxResultTailBytes = 256 * 1024

	maxResultSummaryRunes = 2000
	maxResultJSONDepth    = 64
)

var (
	errResultDuplicateKey = errors.New("duplicate json key")
	errResultTooDeep      = errors.New("json too deep")
	errResultTrailing     = errors.New("trailing json")
)

// resultCodeName is the only mapping accepted by both Agent and Server.
var resultCodeName = map[int]string{
	0: "ISSUE_PRESENT",
	1: "ISSUE_NOT_FOUND",
	2: "INCONCLUSIVE",
}

type resultFrame struct {
	SchemaVersion *int             `json:"schemaVersion"`
	ResultCode    *int             `json:"resultCode"`
	Result        *string          `json:"result"`
	Summary       *string          `json:"summary"`
	Evidence      *json.RawMessage `json:"evidence"`
}

// extractResultPayload scans the bounded raw tail for exactly one valid frame.
// Any malformed, conflicting, duplicated or oversized frame invalidates the
// whole payload; it never guesses the first or last frame.
func extractResultPayload(lines []string) string {
	found := 0
	payload := ""
	for _, line := range lines {
		if !strings.HasPrefix(line, resultFramePrefix) {
			continue
		}
		found++
		if found > 1 {
			return ""
		}
		validated, ok := validateResultFrame(strings.TrimSpace(line[len(resultFramePrefix):]))
		if !ok {
			return ""
		}
		payload = validated
	}
	if found != 1 {
		return ""
	}
	return payload
}

func validateResultFrame(raw string) (string, bool) {
	if raw == "" || len(raw) > maxResultPayloadBytes {
		return "", false
	}
	if err := scanResultJSON(raw); err != nil {
		return "", false
	}
	var frame resultFrame
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&frame); err != nil {
		return "", false
	}
	if frame.SchemaVersion == nil || *frame.SchemaVersion != 1 ||
		frame.ResultCode == nil || frame.Result == nil || frame.Summary == nil || frame.Evidence == nil {
		return "", false
	}
	name, ok := resultCodeName[*frame.ResultCode]
	if !ok || *frame.Result != name {
		return "", false
	}
	if utf8.RuneCountInString(*frame.Summary) > maxResultSummaryRunes {
		return "", false
	}
	evidence := bytes.TrimSpace(*frame.Evidence)
	if len(evidence) == 0 || evidence[0] != '{' {
		return "", false
	}
	var evidenceObject map[string]json.RawMessage
	if err := json.Unmarshal(evidence, &evidenceObject); err != nil {
		return "", false
	}
	var compacted bytes.Buffer
	if err := json.Compact(&compacted, evidence); err != nil {
		return "", false
	}
	canonical := struct {
		SchemaVersion int             `json:"schemaVersion"`
		ResultCode    int             `json:"resultCode"`
		Result        string          `json:"result"`
		Summary       string          `json:"summary"`
		Evidence      json.RawMessage `json:"evidence"`
	}{
		SchemaVersion: 1,
		ResultCode:    *frame.ResultCode,
		Result:        name,
		Summary:       *frame.Summary,
		Evidence:      json.RawMessage(compacted.Bytes()),
	}
	encoded, err := json.Marshal(canonical)
	if err != nil || len(encoded) > maxResultPayloadBytes {
		return "", false
	}
	return string(encoded), true
}

// scanResultJSON validates the complete token stream and rejects duplicate
// object keys. Duplicate keys would make "code/result consistency" ambiguous:
// two parsers could see different last values.
func scanResultJSON(raw string) error {
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.UseNumber()
	if err := scanJSONValue(decoder, 0); err != nil {
		return err
	}
	if _, err := decoder.Token(); err != io.EOF {
		return errResultTrailing
	}
	return nil
}

func scanJSONValue(decoder *json.Decoder, depth int) error {
	if depth > maxResultJSONDepth {
		return errResultTooDeep
	}
	token, err := decoder.Token()
	if err != nil {
		return err
	}
	delim, ok := token.(json.Delim)
	if !ok {
		return nil
	}
	switch delim {
	case '{':
		seen := make(map[string]struct{})
		for decoder.More() {
			keyToken, err := decoder.Token()
			if err != nil {
				return err
			}
			key, ok := keyToken.(string)
			if !ok {
				return errResultTrailing
			}
			if _, duplicate := seen[key]; duplicate {
				return errResultDuplicateKey
			}
			seen[key] = struct{}{}
			if err := scanJSONValue(decoder, depth+1); err != nil {
				return err
			}
		}
		closing, err := decoder.Token()
		if err != nil || closing != json.Delim('}') {
			return errResultTrailing
		}
	case '[':
		for decoder.More() {
			if err := scanJSONValue(decoder, depth+1); err != nil {
				return err
			}
		}
		closing, err := decoder.Token()
		if err != nil || closing != json.Delim(']') {
			return errResultTrailing
		}
	default:
		return errResultTrailing
	}
	return nil
}
