package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// The script's return value is untrusted. Fetch only server receipts, from the configured task and origin.
func downloadArtifact(client *Client, dir string, receipt Value) error {
	name := objStr(receipt, "relativePath")
	size, err := strconv.ParseInt(pyStr(objGet(receipt, "size")), 10, 64)
	digest := objStr(receipt, "sha256")
	if err != nil || size < 0 || len(digest) != 64 || !fs.ValidPath(name) || name == "." || strings.ContainsAny(name, `\:%?#`) || !filepath.IsLocal(filepath.FromSlash(name)) {
		return fmt.Errorf("invalid task artifact receipt")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(client.Timeout*float64(time.Second)))
	defer cancel()
	u := url.URL{Path: fmt.Sprintf("/data/%d/%s", client.TaskID, name)}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, client.BaseURL+u.EscapedPath(), nil)
	if err != nil {
		return err
	}
	res, err := client.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return fmt.Errorf("%s: HTTP %d", name, res.StatusCode)
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer root.Close()
	prefix := ""
	for _, part := range strings.Split(path.Dir(name), "/") {
		prefix = filepath.Join(prefix, part)
		if err := root.Mkdir(prefix, 0700); err != nil && !os.IsExist(err) {
			return err
		}
	}
	local := filepath.FromSlash(name)
	f, err := root.OpenFile(local, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	h := sha256.New()
	n, copyErr := io.CopyN(io.MultiWriter(f, h), res.Body, size)
	var extra [1]byte
	_, end := io.ReadFull(res.Body, extra[:])
	closeErr := f.Close()
	if copyErr != nil || end != io.EOF || closeErr != nil || n != size || hex.EncodeToString(h.Sum(nil)) != digest {
		root.Remove(local)
		return fmt.Errorf("%s: incomplete download or SHA-256 mismatch", name)
	}
	return nil
}
