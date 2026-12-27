package main

import "testing"

func TestHandoffReason(t *testing.T) {
	for _, reason := range []string{"SECONDARY_HANDOFF", "DISPLAY_SWITCHED"} {
		code, source := planV2Reason(&planV2Receipt{Result: "HELD", Reason: reason})
		if code != reason || source != "device_reported" {
			t.Fatalf("%s: %s %s", reason, code, source)
		}
	}
	code, _ := planV2Reason(&planV2Receipt{Result: "HELD", Reason: "unknown"})
	if code != "REASON_UNRECOGNIZED" {
		t.Fatal(code)
	}
}
