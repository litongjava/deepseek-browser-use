package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSensitiveBatchKeepsEvidenceWithoutPayloads(t *testing.T) {
	req, _ := DecodeJSON(`{"method":"commands","params":{"commands":[{"input_text":{"index":1,"text":"PRIVATE"}},{"execute_js":{"body":"PRIVATE"}}]}}`)
	res, _ := DecodeJSON(`{"ok":false,"msg":"PRIVATE","data":{"planned":3,"notExecuted":1,"results":[{"index":0,"command":"input_text","ok":true,"data":{"value":"PRIVATE","actionStatus":"completed","result":{"status":"PRIVATE"}}},{"index":1,"command":"execute_js","ok":false,"msg":"PRIVATE","data":{"errorCode":"COMMAND_TIMEOUT","execution":{"stage":"readback","actionStatus":"unknown"}},"expectResult":{"passed":false,"actual":"PRIVATE"}}]}}`)
	dir := t.TempDir()
	c := &Client{Record: true, RecordDir: dir}
	c.recordCall("commands", req, &Response{Envelope: res}, "")
	for _, name := range []string{"001.req.json", "001.res.json", "steps.log"} {
		b, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil || strings.Contains(string(b), "PRIVATE") {
			t.Fatalf("%s: %v %s", name, err, b)
		}
	}
	b, _ := os.ReadFile(filepath.Join(dir, "001.res.json"))
	saved, err := DecodeJSON(string(b))
	if err != nil {
		t.Fatal(err)
	}
	children := reportBatchSteps(objGet(saved, "data"))
	if len(children) != 3 || objStr(children[0], "status") != "success" || objStr(children[1], "status") != "unknown" || objStr(children[2], "status") != "skipped" {
		t.Fatal(EncodeJSON(children, encIndent2))
	}
	if !strings.Contains(EncodeJSON(res, encCompact), "PRIVATE") {
		t.Fatal("mutated live response")
	}
}

func TestJobRecordingDoesNotReExposeSensitiveResult(t *testing.T) {
	req := ObjOf("method", "get_job")
	data, _ := DecodeJSON(`{"status":"done","data":{"results":[{"index":0,"command":"execute_js","ok":true,"data":{"result":"PRIVATE"}}]}}`)
	saved := safeRecordedData(data, req)
	if strings.Contains(EncodeJSON(saved, encCompact), "PRIVATE") || len(reportBatchSteps(objGet(saved, "data"))) != 1 {
		t.Fatal(EncodeJSON(saved, encCompact))
	}
}

func TestBatchMigrationReadsFileWithoutClient(t *testing.T) {
	dir := t.TempDir()
	source := filepath.Join(dir, "steps.json")
	os.WriteFile(source, []byte(`[{"get_title":{}}]`), 0600)
	a, err := parseArgs([]string{"batch",source}); if err != nil { t.Fatal(err) }
	var out strings.Builder
	code, err := migrationHint(a,&Printer{ErrOut:&out})
	if code != ExitUsage || err != nil || !strings.Contains(out.String(),"get_title") || !strings.Contains(out.String(),"await browserUse.run") { t.Fatal(code,err,out.String()) }
}
