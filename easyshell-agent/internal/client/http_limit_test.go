package client

import (
	"strings"
	"testing"
)

func TestReadLimitedRejectsOversizedBody(t *testing.T) {
	if _, err := readLimited(strings.NewReader(strings.Repeat("x", 11)), 10); err == nil {
		t.Fatal("expected oversized body error")
	}
	data, err := readLimited(strings.NewReader("12345"), 10)
	if err != nil || string(data) != "12345" {
		t.Fatalf("readLimited = %q, %v", data, err)
	}
}
