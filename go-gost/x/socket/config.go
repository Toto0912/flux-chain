package socket

import "github.com/go-gost/x/config"

func saveConfig() error { return config.Save("gost.json", "json") }
