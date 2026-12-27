package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
)

func TestSameFrameTapCorrection(t *testing.T) {
	last := planV2TraceStep{ActionType: "tap", AppPackage: "demo", HasTapXY: true, TapX: 500, TapY: 400, Result: "APPLIED"}
	trace := &planV2Trace{Steps: []planV2TraceStep{last}, Unchanged: true, ConsecutiveNoEffect: 1}
	frame := &planV2Input{Package: "demo"}
	x, y := 507, 402
	tap := planV2Action{Type: "tap", X: &x, Y: &y}
	check := func(want bool) {
		t.Helper()
		got, _ := isRepeatedLoopAction(tap, frame, trace, detectReflectionTrigger(trace))
		if got != want {
			t.Fatalf("repeated=%v want %v", got, want)
		}
	}
	check(true)
	x = 760
	check(false)
	x = 507
	frame.Package = "another"
	check(false)
	frame.Package = "demo"
	trace.Unchanged = false
	check(false)
}

func TestFreshPageTapAllowed(t *testing.T) {
	trace := &planV2Trace{Steps: []planV2TraceStep{
		{ActionType: "tap", HasTapXY: true, TapX: 500, TapY: 400, PageAnchor: "one"},
		{ActionType: "tap", HasTapXY: true, TapX: 507, TapY: 402, PageAnchor: "two"},
	}}
	if detectReflectionTrigger(trace).Triggered {
		t.Fatal("changed page was treated as a loop")
	}
}

func TestLaunchWaitRecovery(t *testing.T) {
	for _, proposal := range []string{"back", "wait"} {
		t.Run(proposal, func(t *testing.T) {
			f := newCancelWireFixture(t)
			f.version = "89"
			in := fixtureV36Image(t)
			in.Apps = []planV2App{{Package: in.Package, Version: "1", Label: "Demo", Signer: digest("fixture")}}
			in.TaskID = "task_" + strings.Repeat("d", 32)
			in.Version = "1"
			in.Level, in.Image = "", ""
			in.Capabilities = []string{"open_app", "back", "wait", "observe", "fail"}
			var out planV2Output
			for step := 1; step <= 5; step++ {
				in.Step = step
				in.FrameID = fmt.Sprintf("%032x", step)
				answer := "wait"
				if step == 1 {
					in.Package = "com.wangzan101.mika.dev"
					in.Controls = nil
					answer = "open_app"
				} else {
					in.Package = "org.example.demo"
					in.Controls = []planV2Node{{Ref: "e1", Role: "Text", Text: "Demo"}}
					in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "APPLIED"}
				}
				if step == 5 {
					answer = proposal
				}
				f.g.control.upstream.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
					action := map[string]string{"action_type": answer}
					if answer == "open_app" {
						action["package_name"] = "org.example.demo"
					}
					msg, _ := json.Marshal(action)
					body := fmt.Sprintf(`{"choices":[{"message":{"content":%q},"finish_reason":"stop"}]}`, string(msg))
					return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(body))}, nil
				})
				raw := f.post("agent/step", "v2", false, &in, 200)
				out = planV2Output{}
				if err := json.Unmarshal([]byte(raw), &out); err != nil {
					t.Fatal(err)
				}
				if step == 1 {
					f.post("tasks/state", "v2", false, map[string]string{"task_id": in.TaskID, "state": "STATUS", "action_id": out.ActionID}, 200)
				}
				if step < 5 && out.Type != answer {
					t.Fatalf("step %d: %s", step, raw)
				}
				if step == 5 && out.Type != "fail" {
					t.Fatalf("unexpected action after launch and three waits: %s", out.Type)
				}
			}
		})
	}
}
