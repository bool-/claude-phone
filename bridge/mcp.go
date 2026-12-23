package main

// A small MCP server (streamable HTTP, JSON responses, stateless) so any Claude can read the owner's
// texts and send one after a yes: desktop Claude as a connector, and phone Claude through the API's MCP
// connector. Hand-written JSON-RPC, no SDK: initialize, ping, tools/list, tools/call.
//
//   POST /mcp   (Authorization: Bearer <BRIDGE_TOKEN>)
//
// Message bodies are never logged. Sending takes two calls: a draft, then the same recipient and text
// again with confirmed=true at least a couple of seconds later (drafts.go). The description reserves the
// second one for after the user said yes, but the bridge can't check that they did.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	_ "image/gif"
	_ "image/png"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
	_ "time/tzdata"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/gmproto"
)

const mcpLatestProtocol = "2025-06-18"

var mcpProtocols = map[string]bool{"2025-06-18": true, "2025-03-26": true, "2024-11-05": true}

type rpcRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type rpcResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

// toolResult is an MCP tools/call result: text and image content blocks.
type toolResult struct {
	Content []map[string]any `json:"content"`
	IsError bool             `json:"isError,omitempty"`
}

func textResult(s string) toolResult {
	return toolResult{Content: []map[string]any{{"type": "text", "text": s}}}
}

func errorResult(s string) toolResult {
	r := textResult(s)
	r.IsError = true
	return r
}

var mcpTools = []map[string]any{
	{
		"name": "list_texts",
		"description": "Reads the owner's recently received texts (RCS and SMS, through their Google Messages), newest " +
			"first: who, when, the message, and whether it's a photo or unread. Use for \"what did Jamie say\", \"any " +
			"new texts\", \"read my latest texts\". Photos show as [photo]; look_at_text_photo can see them.",
		"inputSchema": map[string]any{
			"type": "object",
			"properties": map[string]any{
				"from":        map[string]any{"type": "string", "description": "Only texts from this person: a name as Google Messages shows it, or a phone number."},
				"unread_only": map[string]any{"type": "boolean", "description": "Only unread texts."},
				"limit":       map[string]any{"type": "integer", "description": "How many, default 10, at most 30."},
			},
		},
		"annotations": map[string]any{"title": "Read texts", "readOnlyHint": true, "openWorldHint": false},
	},
	{
		"name": "look_at_text_photo",
		"description": "Returns a photo someone texted the owner, so you can see what's in it. The newest photo, or the " +
			"newest from a person.",
		"inputSchema": map[string]any{
			"type": "object",
			"properties": map[string]any{
				"from": map[string]any{"type": "string", "description": "Only photos from this person (name or number)."},
			},
		},
		"annotations": map[string]any{"title": "Look at a texted photo", "readOnlyHint": true, "openWorldHint": false},
	},
	{
		"name": "send_text",
		"description": "Sends a text from the owner's phone (as RCS through Google Messages). First call it without " +
			"confirmed: that only returns the draft. Show the draft to the user, and call again with confirmed true " +
			"only after they explicitly say yes to that exact recipient and message. Never confirm on your own. A " +
			"confirmed call that doesn't match a draft from the last two minutes sends nothing and returns the draft again.",
		"inputSchema": map[string]any{
			"type": "object",
			"properties": map[string]any{
				"to":        map[string]any{"type": "string", "description": "Phone number, or the name of someone the owner has texted recently."},
				"text":      map[string]any{"type": "string", "description": "The message, written the way the owner would."},
				"confirmed": map[string]any{"type": "boolean", "description": "True only after the user said yes to this exact draft."},
			},
			"required": []string{"to", "text"},
		},
		"annotations": map[string]any{"title": "Send a text", "readOnlyHint": false, "destructiveHint": true, "openWorldHint": true},
	},
	{
		"name": "bridge_status",
		"description": "Whether the Google Messages bridge is connected, reconnecting by itself, or needs the owner to re-pair it.",
		"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		"annotations": map[string]any{"title": "Bridge status", "readOnlyHint": true, "openWorldHint": false},
	},
}

func mcpHandler(client *libgm.Client) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			// No server-to-client stream: everything is a POST with a JSON reply.
			w.Header().Set("Allow", "POST")
			http.Error(w, "use POST", http.StatusMethodNotAllowed)
			return
		}
		var req rpcRequest
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
			writeRPC(w, rpcResponse{JSONRPC: "2.0", ID: json.RawMessage("null"), Error: &rpcError{-32700, "parse error"}})
			return
		}
		if len(req.ID) == 0 {
			// A notification (notifications/initialized and the like): nothing to answer.
			w.WriteHeader(http.StatusAccepted)
			return
		}
		resp := rpcResponse{JSONRPC: "2.0", ID: req.ID}
		switch req.Method {
		case "initialize":
			var p struct {
				ProtocolVersion string `json:"protocolVersion"`
			}
			_ = json.Unmarshal(req.Params, &p)
			version := mcpLatestProtocol
			if mcpProtocols[p.ProtocolVersion] {
				version = p.ProtocolVersion
			}
			resp.Result = map[string]any{
				"protocolVersion": version,
				"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
				"serverInfo":      map[string]any{"name": "claude-phone-texts", "version": "1"},
				"instructions": "The owner's texts, read and sent through their phone's Google Messages. Never send " +
					"without their explicit yes to the exact draft.",
			}
		case "ping":
			resp.Result = map[string]any{}
		case "tools/list":
			resp.Result = map[string]any{"tools": mcpTools}
		case "tools/call":
			var p struct {
				Name      string          `json:"name"`
				Arguments json.RawMessage `json:"arguments"`
			}
			if err := json.Unmarshal(req.Params, &p); err != nil {
				resp.Error = &rpcError{-32602, "invalid params"}
				break
			}
			ctx, cancel := context.WithTimeout(r.Context(), 50*time.Second)
			result := callTool(ctx, client, p.Name, p.Arguments)
			cancel()
			lg := logger()
			lg.Info().Str("tool", p.Name).Bool("is_error", result.IsError).Msg("mcp tool call")
			resp.Result = result
		default:
			resp.Error = &rpcError{-32601, "method not found: " + req.Method}
		}
		writeRPC(w, resp)
	}
}

func writeRPC(w http.ResponseWriter, resp rpcResponse) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(resp)
}

func callTool(ctx context.Context, client *libgm.Client, name string, raw json.RawMessage) toolResult {
	var args struct {
		From       string `json:"from"`
		UnreadOnly bool   `json:"unread_only"`
		Limit      int    `json:"limit"`
		To         string `json:"to"`
		Text       string `json:"text"`
		Confirmed  bool   `json:"confirmed"`
	}
	if len(raw) > 0 {
		_ = json.Unmarshal(raw, &args)
	}
	if name == "bridge_status" {
		st := healthStatus(client)
		switch {
		case st["connected"] == true:
			return textResult("Connected to Google Messages.")
		case st["needs_repair"] == true:
			return textResult("Google signed the bridge out; the owner needs to re-pair it (tools\\repair-bridge.ps1).")
		default:
			return textResult("Disconnected; the bridge is reconnecting by itself.")
		}
	}
	if !client.IsConnected() {
		return errorResult("The Google Messages bridge isn't connected right now, so texts can't be read or sent.")
	}
	switch name {
	case "list_texts":
		return listTexts(ctx, args.From, args.UnreadOnly, args.Limit)
	case "look_at_text_photo":
		return lookAtTextPhoto(ctx, args.From)
	case "send_text":
		return mcpSendText(ctx, client, args.To, args.Text, args.Confirmed)
	}
	return errorResult("unknown tool " + name)
}

// fromMatches: a number matches on its digits; a name matches the sender's name, case-insensitively.
func fromMatches(m inMsg, from string) bool {
	if from == "" {
		return true
	}
	if d := digits10(from); len(d) >= 7 {
		return digits10(m.From) == d
	}
	return strings.Contains(strings.ToLower(m.FromName), strings.ToLower(strings.TrimSpace(from)))
}

func listTexts(ctx context.Context, from string, unreadOnly bool, limit int) toolResult {
	if limit < 1 {
		limit = 10
	}
	if limit > 30 {
		limit = 30
	}
	all, err := readInbound(ctx, 0, "", 50, inboundPerThread)
	if err != nil {
		return errorResult("Couldn't read texts: " + err.Error())
	}
	var lines []string
	for _, m := range all {
		if !fromMatches(m, from) || (unreadOnly && !m.Unread) {
			continue
		}
		who := m.FromName
		if who == "" {
			who = m.From
		} else if m.From != "" && who != m.From {
			who += " (" + m.From + ")"
		}
		body := m.Text
		if m.Media != "" {
			kind := "[photo]"
			if !strings.HasPrefix(m.Media, "image/") {
				kind = "[" + strings.SplitN(m.Media, "/", 2)[0] + "]"
			}
			body = strings.TrimSpace(kind + " " + body)
		}
		flag := ""
		if m.Unread {
			flag = " (unread)"
		}
		lines = append(lines, fmt.Sprintf("%d. From %s, %s%s: %s", len(lines)+1, who, localTime(m.Time), flag, body))
		if len(lines) == limit {
			break
		}
	}
	if len(lines) == 0 {
		scope := ""
		if from != "" {
			scope = " from " + from
		}
		if unreadOnly {
			return textResult("No unread texts" + scope + " in the last week.")
		}
		return textResult("No texts" + scope + " in the last week.")
	}
	return textResult(fmt.Sprintf("%d texts, newest first (times are %s):\n%s", len(lines), zoneName(), strings.Join(lines, "\n")))
}

func lookAtTextPhoto(ctx context.Context, from string) toolResult {
	all, err := readInbound(ctx, 0, "", 50, inboundPerThread)
	if err != nil {
		return errorResult("Couldn't read texts: " + err.Error())
	}
	for _, m := range all {
		if !strings.HasPrefix(m.Media, "image/") || !fromMatches(m, from) {
			continue
		}
		mediaRefs.Lock()
		ref, ok := mediaRefs.byMsg[m.ID]
		mediaRefs.Unlock()
		if !ok {
			continue
		}
		if ref.id == "" {
			if ref, err = fullMedia(ctx, m.ID, ref); err != nil {
				return errorResult("The photo couldn't be fetched from the phone: " + err.Error())
			}
		}
		body, err := inboundClient.DownloadMedia(ctx, ref.id, ref.key)
		if err != nil {
			return errorResult("The photo couldn't be downloaded: " + err.Error())
		}
		data, err := io.ReadAll(io.LimitReader(body, 20<<20))
		body.Close()
		if err != nil {
			return errorResult("The photo couldn't be downloaded: " + err.Error())
		}
		img, mime := data, ref.mime
		if small, err := downscaleJPEG(data, 1568); err == nil {
			img, mime = small, "image/jpeg"
		}
		who := m.FromName
		if who == "" {
			who = m.From
		}
		caption := ""
		if m.Text != "" {
			caption = fmt.Sprintf(", with the caption %q", m.Text)
		}
		return toolResult{Content: []map[string]any{
			{"type": "image", "data": base64.StdEncoding.EncodeToString(img), "mimeType": mime},
			{"type": "text", "text": fmt.Sprintf("Photo %s texted, %s%s.", who, localTime(m.Time), caption)},
		}}
	}
	if from != "" {
		return textResult("No photo from " + from + " in the recent texts.")
	}
	return textResult("No photos in the recent texts.")
}

func mcpSendText(ctx context.Context, client *libgm.Client, to, text string, confirmed bool) toolResult {
	to, text = strings.TrimSpace(to), strings.TrimSpace(text)
	if to == "" || text == "" {
		return errorResult("send_text needs both to and text.")
	}
	number, who := resolveRecipient(ctx, to)
	if number == "" {
		return errorResult(fmt.Sprintf("No phone number for %q: use a number, or the name of someone the owner texted recently.", to))
	}
	draft, ok := textDraft{}, false
	if confirmed {
		draft, ok = sendDrafts.redeem(number, text)
	}
	if !ok {
		sendDrafts.issue(number, who, text)
		return textResult(fmt.Sprintf("Draft only, nothing sent. To %s: %q. Show this to the user; send only after they "+
			"say yes to it, by calling send_text again with confirmed true and the same recipient and text.", who, text))
	}
	// Send what was shown.
	number, who, text = draft.number, draft.who, draft.text
	conv, err := conversationFor(ctx, client, number)
	if err != nil {
		return errorResult("Couldn't open the conversation: " + err.Error())
	}
	participant, sim := simFrom(conv)
	payload := textPayload(conv.GetConversationID(), text, participant, sim, tmpID())
	if _, err := client.SendMessage(ctx, payload); err != nil {
		lg := logger()
		lg.Warn().Str("via", "mcp").Str("to_tail", tail4(number)).Err(err).Msg("send failed")
		return errorResult("The text didn't send: " + err.Error())
	}
	lg := logger()
	lg.Info().Str("kind", "text").Str("via", "mcp").Str("to_tail", tail4(number)).Msg("sent via bridge")
	return textResult(fmt.Sprintf("Sent to %s.", who))
}

// resolveRecipient turns a number or a recent sender's name into a number and a name to show.
func resolveRecipient(ctx context.Context, to string) (number, who string) {
	if d := digits10(to); len(d) >= 7 {
		return to, to
	}
	convs, err := recentConversations(ctx)
	if err != nil {
		return "", ""
	}
	want := strings.ToLower(to)
	for _, c := range convs {
		if c.GetIsGroupChat() {
			continue
		}
		for _, p := range c.GetParticipants() {
			if !p.GetIsMe() && p.GetID().GetNumber() != "" && strings.Contains(strings.ToLower(p.GetFullName()), want) {
				return p.GetID().GetNumber(), p.GetFullName()
			}
		}
	}
	return "", ""
}

var _ = gmproto.MessageStatusType_INCOMING_COMPLETE // gmproto is used through the shared helpers

// localTime formats a unix-ms time in the owner's zone (TZ, default UTC).
func localTime(ms int64) string {
	return time.UnixMilli(ms).In(ownerZone()).Format("Mon Jan 2, 3:04 PM")
}

func ownerZone() *time.Location {
	name := os.Getenv("TZ")
	if name == "" {
		name = "UTC"
	}
	if loc, err := time.LoadLocation(name); err == nil {
		return loc
	}
	return time.UTC
}

func zoneName() string {
	name, _ := time.Now().In(ownerZone()).Zone()
	return name
}

// downscaleJPEG decodes a PNG, JPEG or GIF and re-encodes it as JPEG no bigger than maxEdge on its long
// side (nearest-neighbour, which is plenty for a model to see it). Standard library only.
func downscaleJPEG(data []byte, maxEdge int) ([]byte, error) {
	src, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return nil, err
	}
	b := src.Bounds()
	w, h := b.Dx(), b.Dy()
	nw, nh := w, h
	if w > maxEdge || h > maxEdge {
		if w >= h {
			nw, nh = maxEdge, h*maxEdge/w
		} else {
			nw, nh = w*maxEdge/h, maxEdge
		}
	}
	dst := image.NewRGBA(image.Rect(0, 0, nw, nh))
	for y := 0; y < nh; y++ {
		sy := b.Min.Y + y*h/nh
		for x := 0; x < nw; x++ {
			dst.Set(x, y, src.At(b.Min.X+x*w/nw, sy))
		}
	}
	var out bytes.Buffer
	if err := jpeg.Encode(&out, dst, &jpeg.Options{Quality: 85}); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}
