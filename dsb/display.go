package main

// serverDisplay returns the configured X display for a backend started without one, such as from
// SSH or a service. Such a backend could not open a visible browser. Empty means nothing to add.
func serverDisplay(goos string, getenv func(string) string) string {
	if goos != "linux" || getenv("DISPLAY") != "" || getenv("WAYLAND_DISPLAY") != "" {
		return ""
	}
	config, _, err := loadConfig()
	if err != nil || config == nil {
		return ""
	}
	return config.Display
}
