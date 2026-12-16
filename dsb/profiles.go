package main

import (
	"regexp"
	"strings"
)

// Validate before building a client: invalid selectors must not launch a backend.
func validateProfileArgs(args *Args) error {
	for _, field := range []struct {
		name  string
		value *string
	}{
		{"--profile", args.Profile}, {"--user-data-dir", args.UserDataDir},
		{"--profile-directory", args.ProfileDirectory}, {"--name", args.ProfileName},
		{"--source-user-data-dir", args.SourceUserDataDir}, {"--source-profile-directory", args.SourceProfileDirectory},
	} {
		if field.value != nil && strings.TrimSpace(*field.value) == "" {
			return usageErrorf("%s must not be empty", field.name)
		}
	}
	if args.Command == "start" {
		if args.Profile != nil && (args.UserDataDir != nil || args.ProfileDirectory != nil) {
			return usageErrorf("--profile cannot be combined with --user-data-dir or --profile-directory")
		}
		if args.ProfileDirectory != nil && args.UserDataDir == nil {
			return usageErrorf("--profile-directory requires --user-data-dir")
		}
		if args.Accessibility && (args.Headless || args.AdbSerial != nil || !regexp.MustCompile(`^:[0-9]{1,5}(\.[0-9]{1,3})?$`).MatchString(derefOr(args.Display, ""))) {
			return usageErrorf("--accessibility requires headed Linux Chrome with a local --display :N")
		}
		if hasProfileSelection(args) || args.Accessibility {
			switch strings.ToLower(strings.TrimSpace(derefOr(args.Browser, ""))) {
			case "", "auto", "chrome", "google-chrome":
			default:
				return usageErrorf("explicit profile selection and --accessibility require Chrome; use --browser chrome")
			}
		}
	}
	if args.Command == "profile" {
		switch derefOr(args.Action, "") {
		case "list":
			if args.ProfileName != nil || args.SourceUserDataDir != nil || args.SourceProfileDirectory != nil {
				return usageErrorf("profile list does not accept clone options")
			}
		case "delete":
			if args.ProfileName == nil {
				return usageErrorf("profile delete requires --name")
			}
			if args.SourceUserDataDir != nil || args.SourceProfileDirectory != nil {
				return usageErrorf("profile delete does not accept clone options")
			}
		case "clone":
			if args.ProfileName == nil || args.SourceUserDataDir == nil {
				return usageErrorf("profile clone requires --name and --source-user-data-dir")
			}
		default:
			return usageErrorf("profile action must be list, clone or delete")
		}
	}
	return nil
}

func hasProfileSelection(args *Args) bool {
	return args.Profile != nil || args.UserDataDir != nil || args.ProfileDirectory != nil
}

// Old servers can ignore unknown start parameters. Refuse before sending start.
func startWithProfile(client CommandAPI, args *Args, browser string) (*Response, error) {
	if err := validateProfileArgs(args); err != nil {
		return nil, err
	}
	if args.Display != nil && args.Headless {
		return nil, usageErrorf("--display 只用于显示窗口,不能与 --headless 同用")
	}
	if args.Ephemeral && hasProfileSelection(args) {
		return nil, usageErrorf("--ephemeral 会自建临时 profile,不能与 --profile / --user-data-dir 同用")
	}
	newOptions := args.Display != nil || args.Ephemeral
	if !hasProfileSelection(args) && !args.FakeMedia && !newOptions {
		return client.Start(browser, args.Headless, nil)
	}
	methods, err := client.Methods()
	if err != nil {
		return nil, err
	}
	if !methods.Ok() {
		return methods, nil
	}
	advertised := map[string]bool{}
	for _, method := range asArray(objGet(methods.Data(), "methods")) {
		if name, ok := method.(string); ok {
			advertised[name] = true
		}
	}
	if hasProfileSelection(args) && !advertised["list_profiles"] {
		return nil, usageErrorf("backend does not advertise list_profiles; explicit profile selection requires an updated backend. No start request was sent")
	}
	// fakeMedia shipped together with grant_permissions; an older backend would silently ignore it
	if args.FakeMedia && !advertised["grant_permissions"] {
		return nil, usageErrorf("backend does not advertise grant_permissions; --fake-media requires an updated backend (dsb server build && dsb server restart). No start request was sent")
	}
	// An older backend would silently ignore these and open the browser somewhere else.
	if newOptions && !advertised["keyboard_type"] {
		return nil, usageErrorf("backend does not support --display/--ephemeral; rebuild it (dsb server build) and restart")
	}
	params := ObjOf("headless", args.Headless)
	if hasProfileSelection(args) || args.Accessibility {
		browser = "chrome"
	}
	if browser != "" {
		params.Set("browser", browser)
	}
	if args.Profile != nil {
		params.Set("profile", *args.Profile)
	}
	if args.UserDataDir != nil {
		params.Set("userDataDir", *args.UserDataDir)
	}
	if args.ProfileDirectory != nil {
		params.Set("profileDirectory", *args.ProfileDirectory)
	}
	if args.FakeMedia {
		params.Set("fakeMedia", true)
	}
	if args.Display != nil {
		params.Set("display", *args.Display)
	}
	if args.Ephemeral {
		params.Set("ephemeral", true)
	}
	if args.Accessibility {
		details, err := client.Command("list_methods", ObjOf("filter", "start", "details", true), nil, 0, "list_methods")
		if err != nil || !details.Ok() {
			return details, err
		}
		supported := false
		for _, schema := range asArray(objGet(details.Data(), "schemas")) {
			if objStr(schema, "method") == "start" && strings.Contains(" "+objStr(schema, "parameters")+" ", " accessibility:boolean ") {
				supported = true
			}
		}
		if !supported {
			return nil, usageErrorf("backend does not advertise --accessibility; no start request was sent")
		}
		params.Set("accessibility", true)
	}
	return client.Command("start", params, nil, 0, "start")
}

func cmdProfiles(client CommandAPI, args *Args, out *Printer) (int, error) {
	if err := validateProfileArgs(args); err != nil {
		return 0, err
	}
	method := "list_profiles"
	params := NewObj()
	if args.Command == "profile" && derefOr(args.Action, "") == "clone" {
		method = "clone_profile"
		params.Set("name", *args.ProfileName)
		params.Set("sourceUserDataDir", *args.SourceUserDataDir)
		params.Set("sourceProfileDirectory", derefOr(args.SourceProfileDirectory, "Default"))
	}
	if args.Command == "profile" && derefOr(args.Action, "") == "delete" {
		method = "delete_profile"
		params.Set("name", *args.ProfileName)
	}
	response, err := client.Command(method, params, nil, 0, method)
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		if out.Mode == "json" {
			out.JSON(value)
		} else {
			out.Response(response, method, false, 0, false, nil)
		}
	}
	return verdict(response), nil
}
