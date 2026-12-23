package main

import (
	"context"
	"fmt"
	"strings"
	"testing"
	"time"
)

const draftTo = "+1 (555) 010-0123"

// draftClock is a store whose clock the test moves by hand.
func draftClock() (*draftStore, *time.Time) {
	now := time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)
	s := newDraftStore()
	s.now = func() time.Time { return now }
	return s, &now
}

func TestDraftConfirmedLater(t *testing.T) {
	s, now := draftClock()
	s.issue(draftTo, "Sam", "running late")
	*now = now.Add(5 * time.Second)
	// The same number written another way is the same recipient.
	d, ok := s.redeem("555-010-0123", "running late")
	if !ok || d.number != draftTo || d.who != "Sam" || d.text != "running late" {
		t.Fatalf("draft not redeemed: %+v %v", d, ok)
	}
	if _, again := s.redeem(draftTo, "running late"); again {
		t.Fatal("one draft sent twice")
	}
}

func TestDraftRefused(t *testing.T) {
	cases := []struct {
		name, to, text string
		wait           time.Duration
	}{
		{"too soon", draftTo, "running late", draftMinAge - time.Millisecond},
		{"expired", draftTo, "running late", draftLifetime},
		{"other text", draftTo, "running late!", 5 * time.Second},
		{"other recipient", "+1 555 010 0199", "running late", 5 * time.Second},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			s, now := draftClock()
			s.issue(draftTo, "Sam", "running late")
			*now = now.Add(c.wait)
			if _, ok := s.redeem(c.to, c.text); ok {
				t.Fatal("sent without a matching draft")
			}
		})
	}
}

func TestDraftShownAgainRestartsItsClock(t *testing.T) {
	s, now := draftClock()
	s.issue(draftTo, "Sam", "hi")
	*now = now.Add(5 * time.Second)
	s.issue(draftTo, "Sam", "hi")
	if _, ok := s.redeem(draftTo, "hi"); ok {
		t.Fatal("sent right after the draft was shown again")
	}
}

func TestDraftsAreCapped(t *testing.T) {
	s, now := draftClock()
	for i := 0; i < maxDrafts+10; i++ {
		s.issue(draftTo, "Sam", fmt.Sprint("draft ", i))
		*now = now.Add(time.Millisecond)
	}
	if len(s.drafts) != maxDrafts {
		t.Fatalf("%d drafts kept, want %d", len(s.drafts), maxDrafts)
	}
	*now = now.Add(5 * time.Second)
	if _, ok := s.redeem(draftTo, "draft 0"); ok {
		t.Fatal("the oldest draft should have been dropped")
	}
	if _, ok := s.redeem(draftTo, fmt.Sprint("draft ", maxDrafts+9)); !ok {
		t.Fatal("the newest draft should be kept")
	}
}

// A first call that already says confirmed must come back as a draft. The nil client proves nothing was
// sent: sending would dereference it.
func TestSendTextFirstCallNeverSends(t *testing.T) {
	old := sendDrafts
	t.Cleanup(func() { sendDrafts = old })
	sendDrafts = newDraftStore()
	for i := 0; i < 2; i++ { // and calling straight away again doesn't send either
		r := mcpSendText(context.Background(), nil, draftTo, "hello", true)
		text, _ := r.Content[0]["text"].(string)
		if r.IsError || !strings.Contains(text, "nothing sent") || !strings.Contains(text, "hello") {
			t.Fatalf("call %d: want the draft back, got %q", i+1, text)
		}
	}
}

func TestSendTextIsMarkedDestructive(t *testing.T) {
	for _, tool := range mcpTools {
		if tool["name"] == "send_text" {
			if a := tool["annotations"].(map[string]any); a["destructiveHint"] != true || a["readOnlyHint"] != false {
				t.Fatalf("send_text annotations: %v", a)
			}
			return
		}
	}
	t.Fatal("send_text not listed")
}
