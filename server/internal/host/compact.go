package host

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
)

const (
	compactToolLimit    = 8192
	compactDiffLimit    = 8192
	compactMessageLimit = 24000
	compactPlanLimit    = 120000
	inlineImageMinBytes = 1024
	omittedImageLabel   = "[图片数据已省略]"
	compactTruncMarker  = "\n…【预览已截断，点此查看完整内容】…\n"
)

var embeddedDataImageRe = regexp.MustCompile(`(?i)data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=]+`)

func cloneObject(src Object) Object {
	if src == nil {
		return nil
	}
	dst := make(Object, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

// utf16Len matches Kotlin/JVM String.length (UTF-16 code units).
func utf16Len(s string) int {
	n := 0
	for _, r := range s {
		if r >= 0x10000 {
			n += 2
		} else {
			n++
		}
	}
	return n
}

// utf16Take returns the prefix of s containing at most limit UTF-16 code units,
// matching Kotlin's String.take(limit) on valid BMP/supplementary boundaries.
func utf16Take(s string, limit int) string {
	if limit <= 0 {
		return ""
	}
	n := 0
	for i, r := range s {
		step := 1
		if r >= 0x10000 {
			step = 2
		}
		if n+step > limit {
			return s[:i]
		}
		n += step
	}
	return s
}

func utf16TakeLast(s string, limit int) string {
	if limit <= 0 {
		return ""
	}
	total := utf16Len(s)
	if total <= limit {
		return s
	}
	skip := total - limit
	n := 0
	for i, r := range s {
		step := 1
		if r >= 0x10000 {
			step = 2
		}
		if n >= skip {
			return s[i:]
		}
		n += step
	}
	return ""
}

// truncatePreviewUTF16 bounds s to at most limit UTF-16 code units, preserving
// 1/3 head and 2/3 tail (matching Android boundedText) so trailing errors/links stay visible.
func truncatePreviewUTF16(s string, limit int) (string, bool) {
	total := utf16Len(s)
	if total <= limit {
		return s, false
	}
	markLen := utf16Len(compactTruncMarker)
	if limit <= markLen {
		return utf16TakeLast(s, limit), true
	}
	avail := limit - markLen
	tail := avail * 2 / 3
	head := avail - tail
	return utf16Take(s, head) + compactTruncMarker + utf16TakeLast(s, tail), true
}

// digestParts matches Android's com.gmch.codexremote.data.digestParts byte-for-byte.
func digestParts(values ...string) string {
	h := sha256.New()
	for _, v := range values {
		fmt.Fprintf(h, "%d:", len(v))
		_, _ = h.Write([]byte(v))
	}
	return hex.EncodeToString(h.Sum(nil))
}

func isImageBlock(o Object) bool {
	t := strings.ToLower(str(o["type"]))
	if t == "image" || t == "inputimage" || t == "input_image" {
		return true
	}
	mt := strings.ToLower(str(o["mimeType"]))
	if mt == "" {
		mt = strings.ToLower(str(o["mime_type"]))
	}
	return strings.HasPrefix(mt, "image/")
}

func isDataImageURL(s string) bool {
	if len(s) < inlineImageMinBytes {
		return false
	}
	lower := strings.ToLower(s[:min(len(s), 64)])
	return strings.HasPrefix(lower, "data:image/") && strings.Contains(lower, ";base64,")
}

// stripInlineImageValue recursively strips inline base64 image payloads inside tool
// outputs using copy-on-write so shared test/engine maps are never mutated in place.
func stripInlineImageValue(v any) (any, bool) {
	switch cur := v.(type) {
	case string:
		if len(cur) >= inlineImageMinBytes && strings.Contains(cur, ";") {
			replaced := embeddedDataImageRe.ReplaceAllStringFunc(cur, func(m string) string {
				if len(m) >= inlineImageMinBytes {
					return omittedImageLabel
				}
				return m
			})
			if replaced != cur {
				return replaced, true
			}
		}
		return v, false
	case []any:
		var out []any
		for i, elem := range cur {
			next, changed := stripInlineImageValue(elem)
			if changed {
				if out == nil {
					out = make([]any, len(cur))
					copy(out, cur)
				}
				out[i] = next
			}
		}
		if out != nil {
			return out, true
		}
		return v, false
	case Object, map[string]any:
		o := object(cur)
		imgBlock := isImageBlock(o)
		var out Object
		ensure := func() Object {
			if out == nil {
				out = cloneObject(o)
			}
			return out
		}
		for k, val := range o {
			if imgBlock {
				if k == "data" {
					if s, ok := val.(string); ok && len(s) >= inlineImageMinBytes {
						ensure()[k] = omittedImageLabel
						continue
					}
				}
				if k == "url" || k == "imageUrl" || k == "image_url" {
					if s, ok := val.(string); ok && isDataImageURL(s) {
						ensure()[k] = omittedImageLabel
						continue
					}
				}
			}
			next, changed := stripInlineImageValue(val)
			if changed {
				ensure()[k] = next
			}
		}
		if out != nil {
			return out, true
		}
		return v, false
	default:
		return v, false
	}
}

// stripItemMedia performs lossless removal of inline base64 image blobs and opaque
// encrypted blobs that Android never renders (images are fetched on demand via savedPath).
func stripItemMedia(item Object) (Object, bool) {
	if item == nil {
		return nil, false
	}
	t := str(item["type"])
	switch t {
	case "imageGeneration":
		if _, has := item["result"]; !has {
			return item, false
		}
		out := cloneObject(item)
		delete(out, "result")
		return out, true
	case "userMessage":
		blocks := array(item["content"])
		if len(blocks) == 0 {
			return item, false
		}
		var newBlocks []any
		for i, b := range blocks {
			bo := object(b)
			if bo != nil && str(bo["type"]) == "image" {
				if u := str(bo["url"]); strings.HasPrefix(strings.ToLower(u), "data:") {
					if newBlocks == nil {
						newBlocks = make([]any, len(blocks))
						copy(newBlocks, blocks)
					}
					nb := cloneObject(bo)
					delete(nb, "url")
					newBlocks[i] = nb
				}
			}
		}
		if newBlocks == nil {
			return item, false
		}
		out := cloneObject(item)
		out["content"] = newBlocks
		return out, true
	case "reasoning":
		_, hasSnake := item["encrypted_content"]
		_, hasCamel := item["encryptedContent"]
		if !hasSnake && !hasCamel {
			return item, false
		}
		out := cloneObject(item)
		delete(out, "encrypted_content")
		delete(out, "encryptedContent")
		return out, true
	case "dynamicToolCall", "mcpToolCall", "functionCallOutput":
		var out Object
		ensure := func() Object {
			if out == nil {
				out = cloneObject(item)
			}
			return out
		}
		for _, field := range []string{"contentItems", "result", "error", "output"} {
			if val, ok := item[field]; ok && val != nil {
				if next, changed := stripInlineImageValue(val); changed {
					ensure()[field] = next
				}
			}
		}
		if out != nil {
			return out, true
		}
		return item, false
	default:
		return item, false
	}
}

func stripListMedia(res Object) Object {
	if res == nil {
		return nil
	}
	entries := array(res["data"])
	if len(entries) == 0 {
		return res
	}
	var newEntries []any
	for i, raw := range entries {
		entry := object(raw)
		if entry == nil {
			continue
		}
		item := object(entry["item"])
		if nextItem, changed := stripItemMedia(item); changed {
			if newEntries == nil {
				newEntries = make([]any, len(entries))
				copy(newEntries, entries)
			}
			ne := cloneObject(entry)
			ne["item"] = nextItem
			newEntries[i] = ne
		}
	}
	if newEntries == nil {
		return res
	}
	out := cloneObject(res)
	out["data"] = newEntries
	return out
}

func stripNotifyMedia(msg Object) Object {
	if msg == nil {
		return nil
	}
	p := object(msg["params"])
	if p == nil {
		return msg
	}
	item := object(p["item"])
	if item == nil {
		return msg
	}
	nextItem, changed := stripItemMedia(item)
	if !changed {
		return msg
	}
	out := cloneObject(msg)
	np := cloneObject(p)
	np["item"] = nextItem
	out["params"] = np
	return out
}

func isNonTerminalStatus(status string) bool {
	switch status {
	case "inProgress", "streaming", "running", "pending":
		return true
	default:
		return false
	}
}

func stringifyForCompact(v any) (string, bool) {
	if v == nil {
		return "", false
	}
	if s, ok := v.(string); ok {
		return s, true
	}
	b, err := json.Marshal(v)
	if err != nil {
		return "", false
	}
	return string(b), false
}

// compactItem applies opt-in preview truncation to oversized terminal tool outputs,
// fileChange diffs, and very long messages. Always runs stripItemMedia first.
func compactItem(item Object, outerTurnId string) (Object, bool) {
	if item == nil {
		return nil, false
	}
	cur, changed := stripItemMedia(item)
	if isNonTerminalStatus(str(cur["status"])) {
		return cur, changed
	}
	t := str(cur["type"])
	turnId := outerTurnId
	if turnId == "" {
		turnId = str(cur["turnId"])
	}
	itemId := str(cur["id"])
	out := cur
	cloned := changed
	ensure := func() Object {
		if !cloned {
			out = cloneObject(cur)
			cloned = true
			changed = true
		}
		return out
	}

	switch t {
	case "commandExecution":
		agg := str(cur["aggregatedOutput"])
		if preview, truncated := truncatePreviewUTF16(agg, compactToolLimit); truncated {
			o := ensure()
			o["aggregatedOutput"] = preview
			o["pockethelmTruncated"] = true
			// utf16Len(agg) is strictly <= Android commandDetail(raw).length, so fullItem() never false-fails.
			o["pockethelmOriginalLength"] = utf16Len(agg)
		}
	case "functionCallOutput":
		rawOut := cur["output"]
		s, isStr := stringifyForCompact(rawOut)
		if preview, truncated := truncatePreviewUTF16(s, compactToolLimit); truncated {
			o := ensure()
			o["output"] = preview
			o["pockethelmTruncated"] = true
			if isStr {
				o["pockethelmOriginalLength"] = utf16Len(s)
			} else {
				o["pockethelmOriginalLength"] = 1
			}
		}
	case "mcpToolCall":
		truncatedAny := false
		for _, field := range []string{"result", "error"} {
			val := cur[field]
			if val == nil {
				continue
			}
			s, _ := stringifyForCompact(val)
			if preview, truncated := truncatePreviewUTF16(s, compactToolLimit); truncated {
				ensure()[field] = preview
				truncatedAny = true
			}
		}
		if truncatedAny {
			o := ensure()
			o["pockethelmTruncated"] = true
			// Conservative lower bound avoids Go json.Marshal (\u003c) vs Android org.json (<) mismatch.
			o["pockethelmOriginalLength"] = 1
		}
	case "dynamicToolCall":
		ci := cur["contentItems"]
		if ci != nil {
			s, _ := stringifyForCompact(ci)
			if preview, truncated := truncatePreviewUTF16(s, compactToolLimit); truncated {
				o := ensure()
				// Preserve JSON array shape because Android reads optJSONArray("contentItems").
				o["contentItems"] = []any{Object{"type": "inputText", "text": preview}}
				o["pockethelmTruncated"] = true
				o["pockethelmOriginalLength"] = 1
			}
		}
	case "fileChange":
		changes := array(cur["changes"])
		if len(changes) > 0 {
			var newChanges []any
			totalFullDiff := 0
			anyTrunc := false
			for i, rawChange := range changes {
				ch := object(rawChange)
				if ch == nil {
					continue
				}
				diff := str(ch["diff"])
				totalFullDiff += utf16Len(diff)
				if preview, truncated := truncatePreviewUTF16(diff, compactDiffLimit); truncated {
					if newChanges == nil {
						newChanges = make([]any, len(changes))
						copy(newChanges, changes)
					}
					nc := cloneObject(ch)
					nc["diff"] = preview
					nc["pockethelmTruncated"] = true
					nc["pockethelmOriginalLines"] = strings.Count(diff, "\n") + 1
					nc["pockethelmVersion"] = digestParts(turnId, itemId, str(ch["path"]), diff)[:12]
					newChanges[i] = nc
					anyTrunc = true
				}
			}
			if anyTrunc {
				o := ensure()
				o["changes"] = newChanges
				o["pockethelmTruncated"] = true
				o["pockethelmOriginalLength"] = totalFullDiff
			}
		}
	case "agentMessage":
		text := str(cur["text"])
		if preview, truncated := truncatePreviewUTF16(text, compactMessageLimit); truncated {
			o := ensure()
			o["text"] = preview
			o["pockethelmTruncated"] = true
			o["pockethelmOriginalLength"] = utf16Len(text)
		}
	case "plan":
		// Never truncate plan below MAX_ITEM_TEXT (120k), as PlanActions disables execution when originalLength > 0.
		text := str(cur["text"])
		if preview, truncated := truncatePreviewUTF16(text, compactPlanLimit); truncated {
			o := ensure()
			o["text"] = preview
			o["pockethelmTruncated"] = true
			o["pockethelmOriginalLength"] = utf16Len(text)
		}
	case "userMessage":
		blocks := array(cur["content"])
		if len(blocks) > 0 {
			var newBlocks []any
			totalText := 0
			anyTrunc := false
			for i, b := range blocks {
				bo := object(b)
				if bo == nil {
					continue
				}
				bt := str(bo["type"])
				if bt == "image" || bt == "localImage" {
					continue
				}
				txt := str(bo["text"])
				totalText += utf16Len(txt)
				if preview, truncated := truncatePreviewUTF16(txt, compactMessageLimit); truncated {
					if newBlocks == nil {
						newBlocks = make([]any, len(blocks))
						copy(newBlocks, blocks)
					}
					nb := cloneObject(bo)
					nb["text"] = preview
					newBlocks[i] = nb
					anyTrunc = true
				}
			}
			if anyTrunc {
				o := ensure()
				o["content"] = newBlocks
				o["pockethelmTruncated"] = true
				o["pockethelmOriginalLength"] = totalText
			}
		}
	}
	return out, changed
}

func compactListResult(res Object) Object {
	if res == nil {
		return nil
	}
	entries := array(res["data"])
	if len(entries) == 0 {
		return res
	}
	var newEntries []any
	for i, raw := range entries {
		entry := object(raw)
		if entry == nil {
			continue
		}
		item := object(entry["item"])
		if nextItem, changed := compactItem(item, str(entry["turnId"])); changed {
			if newEntries == nil {
				newEntries = make([]any, len(entries))
				copy(newEntries, entries)
			}
			ne := cloneObject(entry)
			ne["item"] = nextItem
			newEntries[i] = ne
		}
	}
	if newEntries == nil {
		return res
	}
	out := cloneObject(res)
	out["data"] = newEntries
	return out
}
