package main

import (
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestScriptGlobalsInEitherPosition(t *testing.T) {
	flags := []string{"--sensitive", "--no-record", "--raw", "--summary", "--select", "a", "--out", "r.json", "--timeout", "120", "--base-url", "http://localhost:42", "--id", "123"}
	for _, cmd := range [][]string{{"-e", "return 1"}, {"script", "file.js"}} {
		before, err := parseArgs(append(append([]string{}, flags...), cmd...))
		if err != nil {
			t.Fatal(err)
		}
		after, err := parseArgs(append(append([]string{}, cmd...), flags...))
		if err != nil || !reflect.DeepEqual(before, after) {
			t.Fatalf("%v: %v, %v", cmd, after, err)
		}
		if !before.Sensitive || !before.NoRecord || !before.Raw || !before.Compact || *before.Select != "a" || *before.Out != "r.json" || before.Timeout != 120 || *before.BaseURL != "http://localhost:42" || *before.ID != "123" {
			t.Fatalf("lost flag: %+v", before)
		}
	}
}

func TestDownloadUsesTaskReceiptEvenWhenScriptDoesNotReturnIt(t *testing.T) {
	const name = "sub/empty.png"
	const png = "fixture bytes"
	hash := fmt.Sprintf("%x", sha256.Sum256([]byte(png)))
	receipt := ObjOf("relativePath", name, "size", numberFromInt(len(png)), "sha256", hash, "path", "/server/sub/empty.png")
	calls := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		switch r.URL.Path {
		case pathCommand:
			fmt.Fprintf(w, `{"ok":true,"data":{"artifacts":[%s],"result":42}}`, EncodeJSON(receipt, encCompact))
		case "/data/123/" + name:
			fmt.Fprint(w, png)
		default:
			t.Errorf("unexpected URL %q", r.URL)
			w.WriteHeader(404)
		}
	}))
	defer server.Close()
	dir := t.TempDir()
	a, err := parseArgs([]string{"--no-record", "--base-url", server.URL, "--id", "123", "-e", "return 42", "--download-dir", dir})
	if err != nil {
		t.Fatal(err)
	}
	c, err := buildClient(a)
	if err != nil {
		t.Fatal(err)
	}
	code, err := cmdScript(c, a, NewPrinter(a))
	if err != nil || code != 0 || calls != 2 {
		t.Fatalf("exit %d requests %d: %v", code, calls, err)
	}
	b, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil || string(b) != png {
		t.Fatal("wrong downloaded bytes", err)
	}
	if err := downloadArtifact(c, dir, receipt); err == nil {
		t.Fatal("overwrote existing file")
	}
	receipt.Set("relativePath", "../outside.png")
	if err := downloadArtifact(c, dir, receipt); err == nil {
		t.Fatal("accepted traversal")
	}
	receipt.Set("relativePath", name)
	receipt.Set("sha256", fmt.Sprintf("%064d", 0))
	bad := t.TempDir()
	if err := downloadArtifact(c, bad, receipt); err == nil {
		t.Fatal("accepted corrupt response")
	}
	if _, err := os.Stat(filepath.Join(bad, name)); !os.IsNotExist(err) {
		t.Fatal("bad file retained")
	}
}
