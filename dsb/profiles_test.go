package main

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestProfileInvalidArguments(t *testing.T) {
	for _, argv := range [][]string{
		{"start", "--accessibility"}, {"start", "--accessibility", "--display", "host:1"},
		{"start", "--accessibility", "--display", ":77", "--headless"},
		{"start", "--accessibility", "--display", ":77", "--browser", "edge"},
		{"start", "--accessibility", "--display", ":77", "--adb", "test", "--package", "app"},
		{"start", "--headless", "--headful"}, {"start", "--headful", "--headless"},
		{"start", "--profile="}, {"start", "--profile", "  "},
		{"start", "--user-data-dir="}, {"start", "--profile-directory", "Default"},
		{"start", "--profile", "litongjava", "--user-data-dir", "C:/data"},
		{"start", "--profile", "litongjava", "--profile-directory", "Default"},
		{"start", "--profile", "litongjava", "--browser", "firefox"},
		{"start", "--profile", "litongjava", "--browser", "edge"},
		{"profile"}, {"profile", "delete"}, {"profiles", "list"},
		{"profile", "clone"}, {"profile", "clone", "--name", "litongjava"},
		{"profile", "clone", "--name=", "--source-user-data-dir", "C:/data"},
		{"profile", "clone", "--name", "litongjava", "--source-user-data-dir="},
		{"profile", "clone", "--name", "litongjava", "--source-user-data-dir", "C:/data", "--source-profile-directory="},
		{"profile", "list", "--name", "litongjava"},
	} {
		if _, err := parseArgs(argv); err == nil {
			t.Errorf("accepted invalid arguments %v", argv)
		}
	}
}

func TestAccessibilityRequiresAdvertisedStartOption(t *testing.T) {
	for _, supported := range []bool{false, true} {
		starts := 0
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method == http.MethodGet {
				io.WriteString(w, `{"ok":true,"data":{"methods":["start","keyboard_type"]}}`)
				return
			}
			body, _ := io.ReadAll(r.Body)
			value, _ := DecodeJSON(string(body))
			if objStr(value, "method") == "list_methods" {
				params := "display:string"
				if supported {
					params += " accessibility:boolean"
				}
				io.WriteString(w, `{"ok":true,"data":{"schemas":[{"method":"start","parameters":"`+params+`"}]}}`)
				return
			}
			starts++
			want := ObjOf("headless", false, "browser", "chrome", "display", ":77", "ephemeral", true, "accessibility", true)
			if objStr(value, "method") != "start" || EncodeJSON(objGet(value, "params"), encDefault) != EncodeJSON(want, encDefault) {
				t.Errorf("unexpected request: %s", body)
			}
			io.WriteString(w, `{"ok":true,"data":{}}`)
		}))
		code := run([]string{"--base-url", server.URL, "--no-record", "--no-auto-start", "start", "--display", ":77", "--ephemeral", "--accessibility"})
		server.Close()
		if supported != (code == ExitOK) || (supported && starts != 1) || (!supported && starts != 0) {
			t.Fatalf("supported=%v exit=%d starts=%d", supported, code, starts)
		}
	}
}

// All HTTP endpoints are test servers. No browser or profile files are touched.
func TestProfileCommandWireContract(t *testing.T) {
	for _, tc := range []struct {
		argv      []string
		method    string
		params    string
		preflight bool
	}{
		{[]string{"start"}, "start", `{"headless":false}`, false},
		{[]string{"start", "--headful"}, "start", `{"headless":false}`, false},
		{[]string{"start", "--headless"}, "start", `{"headless":true}`, false},
		{[]string{"start", "--profile", "litongjava", "--headful"}, "start", `{"headless":false,"browser":"chrome","profile":"litongjava"}`, true},
		{[]string{"start", "--profile", "litongjava"}, "start", `{"headless":false,"browser":"chrome","profile":"litongjava"}`, true},
		{[]string{"start", "--profile", "litongjava", "--headless"}, "start", `{"headless":true,"browser":"chrome","profile":"litongjava"}`, true},
		{[]string{"start", "--browser", "auto", "--user-data-dir", "C:/User Data", "--profile-directory", "Profile 2"}, "start", `{"headless":false,"browser":"chrome","userDataDir":"C:/User Data","profileDirectory":"Profile 2"}`, true},
		{[]string{"start", "--fake-media", "--headless"}, "start", `{"headless":true,"fakeMedia":true}`, true},
		{[]string{"start", "--fake-media", "--browser", "chromium"}, "start", `{"headless":false,"browser":"chromium","fakeMedia":true}`, true},
		{[]string{"start", "--profile", "litongjava", "--fake-media"}, "start", `{"headless":false,"browser":"chrome","profile":"litongjava","fakeMedia":true}`, true},
	} {
		t.Run(strings.Join(tc.argv, " "), func(t *testing.T) {
			requests, commands := 0, 0
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				requests++
				if r.Method == http.MethodGet {
					io.WriteString(w, `{"ok":true,"data":{"methods":["start","list_profiles","clone_profile","grant_permissions"]}}`)
					return
				}
				commands++
				body, err := io.ReadAll(r.Body)
				if err != nil {
					t.Error(err)
				}
				value, err := DecodeJSON(string(body))
				if err != nil {
					t.Error(err)
				}
				if objStr(value, "method") != tc.method {
					t.Errorf("method: %s", string(body))
				}
				want, _ := DecodeJSON(tc.params)
				if EncodeJSON(objGet(value, "params"), encDefault) != EncodeJSON(want, encDefault) {
					t.Errorf("params: %s; want %s", string(body), tc.params)
				}
				io.WriteString(w, `{"ok":true,"data":{"profiles":[],"profile":{"name":"litongjava"},"copiedFiles":2,"copiedBytes":10,"warning":"Login is not guaranteed"}}`)
			}))
			defer server.Close()
			argv := append([]string{"--base-url", server.URL, "--no-record", "--no-auto-start"}, tc.argv...)
			if code := run(argv); code != ExitOK {
				t.Errorf("exit = %d", code)
			}
			wantRequests := 1
			if tc.preflight {
				wantRequests++
			}
			if requests != wantRequests || commands != 1 {
				t.Errorf("requests=%d commands=%d", requests, commands)
			}
		})
	}
}

type profileFailureClient struct {
	stubBase
	methodsErr error
	calls      int
}

func (c *profileFailureClient) Methods() (*Response, error) { return c.stubResponse(), c.methodsErr }
func (c *profileFailureClient) Command(method string, params Value, taskID *int, timeout float64, label string) (*Response, error) {
	c.calls++
	return c.stubResponse(), nil
}
func TestProfilePreflightNeverStartsOnFailure(t *testing.T) {
	args, err := parseArgs([]string{"start", "--profile", "litongjava"})
	if err != nil {
		t.Fatal(err)
	}
	for _, client := range []*profileFailureClient{
		{stubBase: stubBase{data: ObjOf("methods", []Value{"start"})}},
		{methodsErr: errors.New("unreachable")},
		{stubBase: stubBase{okSet: true, ok: false}},
	} {
		response, err := startWithProfile(client, args, "")
		if err == nil && (response == nil || response.Ok()) {
			t.Fatal("preflight failure returned success")
		}
		if client.calls != 0 {
			t.Fatal("start sent after failed capability check")
		}
	}
}

func TestFakeMediaRefusedByOldBackend(t *testing.T) {
	args, err := parseArgs([]string{"start", "--fake-media"})
	if err != nil {
		t.Fatal(err)
	}
	client := &profileFailureClient{stubBase: stubBase{data: ObjOf("methods", []Value{"start", "list_profiles"})}}
	response, err := startWithProfile(client, args, "")
	if err == nil && (response == nil || response.Ok()) {
		t.Fatal("old backend accepted --fake-media")
	}
	if client.calls != 0 {
		t.Fatal("start sent to a backend that would ignore fakeMedia")
	}
}

func TestProfileBusinessFailureNoFallback(t *testing.T) {
	calls := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet {
			io.WriteString(w, `{"ok":true,"data":{"methods":["list_profiles"]}}`)
			return
		}
		calls++
		io.WriteString(w, `{"ok":false,"error":"Unknown profile"}`)
	}))
	defer server.Close()
	if code := run([]string{"--base-url", server.URL, "--no-record", "--no-auto-start", "start", "--profile", "unknown"}); code != ExitBusiness {
		t.Errorf("exit=%d", code)
	}
	if calls != 1 {
		t.Errorf("sent %d start requests", calls)
	}
}
