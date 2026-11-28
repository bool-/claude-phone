package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/gmproto"
)

// Received texts are read live from the phone's Google Messages history on each request, so
// nothing is stored here and a restart loses nothing. Bodies are never logged.

// inMsg is one received text.
type inMsg struct {
	ID           string `json:"id"`
	From         string `json:"from"`
	Text         string `json:"text"`
	Time         int64  `json:"time"` // unix milliseconds
	Conversation string `json:"conversation_id"`
	// Unread: the conversation is marked unread and this arrived after the user's last reply in it.
	Unread bool `json:"unread"`
	// FromName: the sender's name as Google Messages shows it, for when there's no number (RCS).
	FromName string `json:"from_name,omitempty"`
	// Media: the MIME type of a photo, video or file in the message ("image/jpeg"); fetch it from
	// GET /media?message=<id>. The decryption key stays on the bridge.
	Media string `json:"media,omitempty"`
}

// mediaRefs remembers where each listed message's media lives, so /media can fetch it by message id.
var mediaRefs struct {
	sync.Mutex
	byMsg map[string]mediaRef
	order []string
}

type mediaRef struct {
	id     string // empty until the phone uploads the full file (a placeholder)
	key    []byte
	mime   string
	conv   string // conversation, to re-read the message once the phone has uploaded it
	action string // the part's action id, for requesting the full file
}

const mediaRefsMax = 200

func rememberMedia(msgID string, ref mediaRef) {
	mediaRefs.Lock()
	defer mediaRefs.Unlock()
	if mediaRefs.byMsg == nil {
		mediaRefs.byMsg = map[string]mediaRef{}
	}
	if _, ok := mediaRefs.byMsg[msgID]; !ok {
		mediaRefs.order = append(mediaRefs.order, msgID)
	}
	mediaRefs.byMsg[msgID] = ref
	for len(mediaRefs.order) > mediaRefsMax {
		delete(mediaRefs.byMsg, mediaRefs.order[0])
		mediaRefs.order = mediaRefs.order[1:]
	}
}

// messageMedia returns the first photo, video or file in a message, if any. Its id is empty while
// it's only a placeholder (the phone hasn't uploaded the full file yet).
func messageMedia(conv string, m *gmproto.Message) *mediaRef {
	for _, part := range m.GetMessageInfo() {
		if c, ok := part.GetData().(*gmproto.MessageInfo_MediaContent); ok {
			mc := c.MediaContent
			mime := mc.GetMimeType()
			if mime == "" {
				mime = "application/octet-stream"
			}
			return &mediaRef{id: mc.GetMediaID(), key: mc.GetDecryptionKey(), mime: mime, conv: conv, action: part.GetActionMessageID()}
		}
	}
	return nil
}

// fullMedia asks the phone to upload a placeholder's full file, then re-reads the message until it
// has a media id (the official connector does the same). Up to about 15 seconds.
func fullMedia(ctx context.Context, msgID string, ref mediaRef) (mediaRef, error) {
	if _, err := inboundClient.GetFullSizeImage(ctx, msgID, ref.action); err != nil {
		return ref, err
	}
	for i := 0; i < 15; i++ {
		select {
		case <-ctx.Done():
			return ref, ctx.Err()
		case <-time.After(time.Second):
		}
		msgs, err := inboundClient.FetchMessages(ctx, ref.conv, 12, nil)
		if err != nil {
			continue
		}
		for _, m := range msgs.GetMessages() {
			if m.GetMessageID() != msgID {
				continue
			}
			if got := messageMedia(ref.conv, m); got != nil && got.id != "" {
				rememberMedia(msgID, *got)
				return *got, nil
			}
		}
	}
	return ref, fmt.Errorf("the phone didn't upload the full photo in time")
}

// GET /media?message=<id>: the decrypted photo (or other media) of a message listed by /inbound.
func mediaHandler(w http.ResponseWriter, r *http.Request) {
	if inboundClient == nil || !inboundClient.IsConnected() {
		http.Error(w, "not connected to Google Messages", http.StatusServiceUnavailable)
		return
	}
	msgID := r.URL.Query().Get("message")
	mediaRefs.Lock()
	ref, ok := mediaRefs.byMsg[msgID]
	mediaRefs.Unlock()
	if !ok {
		http.Error(w, "no media known for that message; list it with /inbound first", http.StatusNotFound)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	if ref.id == "" {
		var err error
		if ref, err = fullMedia(ctx, msgID, ref); err != nil {
			http.Error(w, "full photo: "+err.Error(), http.StatusBadGateway)
			return
		}
	}
	body, err := inboundClient.DownloadMedia(ctx, ref.id, ref.key)
	if err != nil {
		http.Error(w, "download: "+err.Error(), http.StatusBadGateway)
		return
	}
	defer body.Close()
	w.Header().Set("Content-Type", ref.mime)
	n, _ := io.Copy(w, io.LimitReader(body, 20<<20))
	lg := logger()
	lg.Info().Str("mime", ref.mime).Int64("bytes", n).Msg("media served")
}

const (
	inboundThreads    = 10 // most recent conversations to look at
	inboundPerThread  = 8  // most recent messages per conversation
	inboundReadTimout = 20 * time.Second
)

var inboundClient *libgm.Client

// setInboundClient gives the handler the connected client.
func setInboundClient(c *libgm.Client) { inboundClient = c }

// The conversation list is kept here and updated by the conversation events Google pushes, so a
// read only fetches messages (~1 s) instead of also listing threads (~2 s). It's re-listed from the
// phone every 10 minutes and after a reconnect, in case events were missed while offline.
var convCache struct {
	sync.Mutex
	byID      map[string]*gmproto.Conversation
	fetchedAt time.Time
	// newThread: a message arrived in a conversation the cache doesn't have yet, so the next read
	// must re-list before answering (a background refresh would miss a first-time texter).
	newThread bool
}

func init() {
	convCache.byID = map[string]*gmproto.Conversation{}
}

const convRefresh = 10 * time.Minute

// noteConversation records a conversation update pushed by Google (new message, read, renamed).
func noteConversation(c *gmproto.Conversation) {
	if c == nil || c.GetConversationID() == "" {
		return
	}
	convCache.Lock()
	defer convCache.Unlock()
	if convCache.byID == nil {
		convCache.byID = map[string]*gmproto.Conversation{}
	}
	convCache.byID[c.GetConversationID()] = c
}

// noteMessage moves a thread to the top when a message arrives in it. A thread the cache doesn't
// know yet makes the next read re-list from the phone.
func noteMessage(m *libgm.WrappedMessage) {
	if m == nil || m.IsOld || m.GetConversationID() == "" {
		return
	}
	convCache.Lock()
	defer convCache.Unlock()
	c, ok := convCache.byID[m.GetConversationID()]
	if !ok {
		convCache.newThread = true
		return
	}
	if m.GetTimestamp() > c.GetLastMessageTimestamp() {
		c.LastMessageTimestamp = m.GetTimestamp()
	}
}

// warmConversations lists the conversations once the bridge is connected, so the first read after a
// start or reconnect doesn't pay the ~2-4 s listing. Gives up quietly after about a minute.
func warmConversations() {
	for i := 0; i < 30; i++ {
		if inboundClient != nil && inboundClient.IsConnected() {
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			started := time.Now()
			_, err := recentConversations(ctx)
			cancel()
			if err == nil {
				lg := logger()
				lg.Info().Int64("ms", time.Since(started).Milliseconds()).Msg("conversation list warmed")
				return
			}
		}
		time.Sleep(2 * time.Second)
	}
}

var convRefreshing atomic.Bool

// convRefreshOnce re-lists conversations in the background, one refresh at a time.
func convRefreshOnce() {
	if !convRefreshing.CompareAndSwap(false, true) {
		return
	}
	go func() {
		defer convRefreshing.Store(false)
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		list, err := inboundClient.ListConversations(ctx, &gmproto.ListConversationsRequest{
			Count:  25,
			Folder: gmproto.ListConversationsRequest_INBOX,
		})
		if err != nil {
			return
		}
		convCache.Lock()
		for _, c := range list.GetConversations() {
			convCache.byID[c.GetConversationID()] = c
		}
		convCache.fetchedAt = time.Now()
		convCache.Unlock()
	}()
}

// invalidateConversations makes the next read re-list from the phone (after a reconnect).
func invalidateConversations() {
	convCache.Lock()
	convCache.fetchedAt = time.Time{}
	convCache.Unlock()
}

// recentConversations returns the inboundThreads most recently active conversations.
func recentConversations(ctx context.Context) ([]*gmproto.Conversation, error) {
	convCache.Lock()
	stale := time.Since(convCache.fetchedAt) > convRefresh
	empty := len(convCache.byID) == 0 || convCache.newThread
	convCache.newThread = false
	convCache.Unlock()
	// With a list in hand, answer from it and refresh in the background: the refresh took up to ~9 s
	// and made every tenth-minute read slow. Only an empty cache (first read) waits for the listing.
	if stale && !empty {
		convRefreshOnce()
		stale = false
	}
	if stale {
		// Fetch without the lock held, so Google's event stream isn't stalled meanwhile.
		list, err := inboundClient.ListConversations(ctx, &gmproto.ListConversationsRequest{
			Count:  25,
			Folder: gmproto.ListConversationsRequest_INBOX,
		})
		if err != nil {
			return nil, err
		}
		convCache.Lock()
		if convCache.byID == nil {
			convCache.byID = map[string]*gmproto.Conversation{}
		}
		for _, c := range list.GetConversations() {
			convCache.byID[c.GetConversationID()] = c
		}
		convCache.fetchedAt = time.Now()
		convCache.Unlock()
	}
	convCache.Lock()
	defer convCache.Unlock()
	all := make([]*gmproto.Conversation, 0, len(convCache.byID))
	for _, c := range convCache.byID {
		all = append(all, c)
	}
	sort.Slice(all, func(i, j int) bool { return all[i].GetLastMessageTimestamp() > all[j].GetLastMessageTimestamp() })
	if len(all) > inboundThreads {
		all = all[:inboundThreads]
	}
	return all, nil
}

// digits10 keeps the last ten digits of a number, so +1 and national forms compare equal.
func digits10(s string) string {
	var b strings.Builder
	for _, r := range s {
		if r >= '0' && r <= '9' {
			b.WriteRune(r)
		}
	}
	all := b.String()
	if len(all) > 10 {
		all = all[len(all)-10:]
	}
	return all
}

// incoming reports whether a message status is a received message (100-199 in Google's numbering).
func incoming(m *gmproto.Message) bool {
	s := int32(m.GetMessageStatus().GetStatus())
	return s >= 100 && s < 200
}

func messageText(m *gmproto.Message) string {
	var parts []string
	for _, part := range m.GetMessageInfo() {
		if c, ok := part.GetData().(*gmproto.MessageInfo_MessageContent); ok && c.MessageContent.GetContent() != "" {
			parts = append(parts, c.MessageContent.GetContent())
		}
	}
	return strings.Join(parts, "\n")
}

// senderNumber finds the phone number of the participant who sent m, never the phone's own line.
func senderNumber(conv *gmproto.Conversation, m *gmproto.Message) string {
	fallback := ""
	for _, p := range conv.GetParticipants() {
		if p.GetIsMe() || p.GetID().GetNumber() == "" {
			continue
		}
		if p.GetID().GetParticipantID() == m.GetParticipantID() {
			return p.GetID().GetNumber()
		}
		if fallback == "" {
			fallback = p.GetID().GetNumber()
		}
	}
	return fallback
}

// senderName is the sender's name as Google Messages shows it: the fallback when the number is empty,
// which left messages "From , today at 5:25 PM" before.
func senderName(conv *gmproto.Conversation, m *gmproto.Message) string {
	for _, p := range conv.GetParticipants() {
		if !p.GetIsMe() && p.GetID().GetParticipantID() == m.GetParticipantID() && p.GetFullName() != "" {
			return p.GetFullName()
		}
	}
	if !conv.GetIsGroupChat() {
		for _, p := range conv.GetParticipants() {
			if !p.GetIsMe() && p.GetFullName() != "" {
				return p.GetFullName()
			}
		}
	}
	return conv.GetName()
}

// GET /inbound?since=<unix ms>&from=<number>&limit=<n>&per_thread=<n>: received texts, newest first.
func inboundHandler(w http.ResponseWriter, r *http.Request) {
	if inboundClient == nil || !inboundClient.IsConnected() {
		http.Error(w, "not connected to Google Messages", http.StatusServiceUnavailable)
		return
	}
	q := r.URL.Query()
	since, _ := strconv.ParseInt(q.Get("since"), 10, 64)
	limit, err := strconv.Atoi(q.Get("limit"))
	if err != nil || limit < 1 || limit > 300 {
		limit = 10
	}
	ctx, cancel := context.WithTimeout(r.Context(), inboundReadTimout)
	defer cancel()
	perThread, _ := strconv.Atoi(q.Get("per_thread"))
	if perThread < 1 || perThread > 100 {
		perThread = inboundPerThread
	}
	out, err := readInbound(ctx, since, q.Get("from"), limit, perThread)
	if err != nil {
		http.Error(w, "list conversations: "+err.Error(), http.StatusBadGateway)
		return
	}
	writeJSON(w, out)
}

// readInbound returns received texts newest first: since (unix ms, 0 = a week), only from a number if
// from is set, at most limit. Shared by GET /inbound and the MCP list_texts tool.
func readInbound(ctx context.Context, since int64, from string, limit, perThread int) ([]inMsg, error) {
	if since == 0 {
		since = time.Now().Add(-7 * 24 * time.Hour).UnixMilli()
	}
	want := ""
	if from != "" {
		want = digits10(from)
	}
	started := time.Now()
	convs, err := recentConversations(ctx)
	if err != nil {
		return nil, err
	}
	listed := time.Now()

	var (
		mu  sync.Mutex
		out []inMsg
		wg  sync.WaitGroup
	)
	for _, conv := range convs {
		if conv.GetLastMessageTimestamp()/1000 < since {
			continue
		}
		if want != "" {
			match := false
			for _, p := range conv.GetParticipants() {
				if !p.GetIsMe() && digits10(p.GetID().GetNumber()) == want {
					match = true
				}
			}
			if !match {
				continue
			}
		}
		wg.Add(1)
		go func(conv *gmproto.Conversation) {
			defer wg.Done()
			msgs, err := inboundClient.FetchMessages(ctx, conv.GetConversationID(), int64(perThread), nil)
			if err != nil {
				return
			}
			// The user's last reply in this thread: anything received after it in an unread thread is unread.
			var lastOut int64
			for _, m := range msgs.GetMessages() {
				// Outgoing statuses are 1-99; tombstones and system notices aren't replies.
				s := int32(m.GetMessageStatus().GetStatus())
				if s >= 1 && s < 100 && m.GetTimestamp()/1000 > lastOut {
					lastOut = m.GetTimestamp() / 1000
				}
			}
			for _, m := range msgs.GetMessages() {
				t := m.GetTimestamp() / 1000
				if !incoming(m) || t < since {
					continue
				}
				text := messageText(m)
				media := messageMedia(conv.GetConversationID(), m)
				// A photo with no caption is still a message (it used to be dropped, so the
				// assistant never knew Jamie sent a picture).
				if text == "" && media == nil {
					continue
				}
				msg := inMsg{
					ID:           m.GetMessageID(),
					From:         senderNumber(conv, m),
					FromName:     senderName(conv, m),
					Text:         text,
					Time:         t,
					Conversation: conv.GetConversationID(),
					Unread:       conv.GetUnread() && t > lastOut,
				}
				if media != nil {
					msg.Media = media.mime
					rememberMedia(m.GetMessageID(), *media)
				}
				mu.Lock()
				out = append(out, msg)
				mu.Unlock()
			}
		}(conv)
	}
	wg.Wait()

	sort.Slice(out, func(i, j int) bool { return out[i].Time > out[j].Time })
	if len(out) > limit {
		out = out[:limit]
	}
	if out == nil {
		out = []inMsg{}
	}
	lg := logger()
	lg.Info().Int("threads", len(convs)).Int("returned", len(out)).
		Int64("list_ms", listed.Sub(started).Milliseconds()).Int64("total_ms", time.Since(started).Milliseconds()).
		Msg("inbound read")
	return out, nil
}
