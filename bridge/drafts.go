package main

// Drafts for the MCP send_text tool. A text goes out only on a second call that repeats a draft this
// bridge itself handed back a moment earlier, so a single call with confirmed=true sends nothing.
//
// What this does and doesn't prove: it takes two calls, for the same recipient and the same text, some
// time apart. That stops a one-shot send, a send whose wording changed after it was shown, and a reflexive
// double call. It does NOT prove the owner said yes: the bridge only hears the model, and a model can
// still make both calls by itself. Real approval has to come from outside the model (for example a prompt
// on the owner's phone); that is future work.

import (
	"strings"
	"sync"
	"time"
)

const (
	// draftLifetime is how long a draft can still be confirmed.
	draftLifetime = 2 * time.Minute
	// draftMinAge is the least time between showing a draft and sending it: nobody reads a draft and
	// answers faster than this.
	draftMinAge = 2 * time.Second
	// maxDrafts caps the memory a client can use by drafting in a loop.
	maxDrafts = 50
)

type textDraft struct {
	number, who, text string
	issued            time.Time
}

type draftStore struct {
	mu     sync.Mutex
	drafts map[string]textDraft
	now    func() time.Time
}

func newDraftStore() *draftStore {
	return &draftStore{drafts: map[string]textDraft{}, now: time.Now}
}

// sendDrafts holds the drafts waiting for a confirmed call. In memory only: a restart forgets them.
var sendDrafts = newDraftStore()

// draftKey is the normalized recipient plus the exact text. A recipient without digits (an address some
// chats use) is compared as written, ignoring case.
func draftKey(number, text string) string {
	to := digits10(number)
	if to == "" {
		to = strings.ToLower(strings.TrimSpace(number))
	}
	return to + "\x00" + text
}

// issue records a draft that is about to be shown. Showing the same draft again restarts its clock.
func (s *draftStore) issue(number, who, text string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	oldest := ""
	for k, d := range s.drafts {
		if now.Sub(d.issued) >= draftLifetime {
			delete(s.drafts, k)
			continue
		}
		if oldest == "" || d.issued.Before(s.drafts[oldest].issued) {
			oldest = k
		}
	}
	key := draftKey(number, text)
	if _, again := s.drafts[key]; !again && len(s.drafts) >= maxDrafts {
		delete(s.drafts, oldest)
	}
	s.drafts[key] = textDraft{number: number, who: who, text: text, issued: now}
}

// redeem takes the matching draft, once, if it was shown long enough ago and hasn't expired. The caller
// sends the returned draft (what was shown), not the arguments of the confirming call.
func (s *draftStore) redeem(number, text string) (textDraft, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	key := draftKey(number, text)
	d, ok := s.drafts[key]
	if !ok {
		return textDraft{}, false
	}
	age := s.now().Sub(d.issued)
	if age >= draftLifetime {
		delete(s.drafts, key)
		return textDraft{}, false
	}
	if age < draftMinAge {
		return textDraft{}, false
	}
	delete(s.drafts, key)
	return d, true
}
