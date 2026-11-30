package socket

import (
	"encoding/json"
	"github.com/go-gost/core/logger"
	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/loader"
	"github.com/go-gost/x/config/parsing/parser"
	xlogger "github.com/go-gost/x/logger"
	"github.com/go-gost/x/registry"
	"os"
	"reflect"
	"testing"
	"time"
)

func TestFailedLimiterSaveRestoresConfiguration(t *testing.T) {
	logger.SetDefault(xlogger.NewLogger())
	cwd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err = os.Chdir(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer os.Chdir(cwd)
	config.Set(&config.Config{})
	if err = os.Mkdir("gost.json", 0700); err != nil {
		t.Fatal(err)
	}
	const name = "full-review-unused-limiter"
	defer registry.TrafficLimiterRegistry().Unregister(name)
	reporter := &WebSocketReporter{}
	reporter.routeCommand(CommandMessage{Type: "AddLimiters", RequestId: "local-check", Data: config.LimiterConfig{Name: name, Limits: []string{"$ 1MB 1MB"}}})
	err = saveConfig()
	has := registry.TrafficLimiterRegistry().IsRegistered(name)
	inMemory := len(config.Global().Limiters)
	t.Logf("unwritable destination: saveFailed=%v registry=%v memoryDefinitions=%d", err != nil, has, inMemory)
	if err == nil || has || inMemory != 0 {
		t.Fatal("unsaved definition remained active")
	}
}

func TestLoaderQuarantinesOnlyMissingManagedLimiter(t *testing.T) {
	logger.SetDefault(xlogger.NewLogger())
	cfg := &config.Config{Limiters: []*config.LimiterConfig{{Name: "53", Limits: []string{"$ 0.2MB 0.2MB"}}}}
	for i, name := range []string{"600_1_2_tcp", "601_1_2_tcp", "602_1_2_tcp", "custom"} {
		c := &config.ServiceConfig{Name: name, Addr: "127.0.0.1:0", Handler: &config.HandlerConfig{Type: "tcp"}, Listener: &config.ListenerConfig{Type: "tcp"}, Limiter: "54"}
		if i == 0 {
			c.Limiter = "53"
		}
		if i == 2 {
			c.Metadata = map[string]any{"paused": true}
		}
		cfg.Services = append(cfg.Services, c)
	}
	defer loader.Load(&config.Config{})
	if err := loader.Load(cfg); err != nil {
		t.Fatal(err)
	}
	for i, c := range cfg.Services {
		if registry.ServiceRegistry().IsRegistered(c.Name) != (i == 0 || i == 3) {
			t.Fatalf("unexpected listener %s", c.Name)
		}
	}
	cfg.Limiters = append(cfg.Limiters, &config.LimiterConfig{Name: "54", Limits: []string{"$ 0.2MB 0.2MB"}})
	if err := loader.Load(cfg); err != nil {
		t.Fatal(err)
	}
	if !registry.ServiceRegistry().IsRegistered("601_1_2_tcp") || registry.ServiceRegistry().IsRegistered("602_1_2_tcp") {
		t.Fatal("reload did not restore the correct listeners")
	}
}

func TestAuxiliarySaveFailureMatrix(t *testing.T) {
	logger.SetDefault(xlogger.NewLogger())
	cwd, _ := os.Getwd()
	if err := os.Chdir(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer os.Chdir(cwd)
	config.Set(&config.Config{})
	for _, kind := range []string{"Chains", "Authers", "Limiters"} {
		name := "check-" + kind
		installed := func() bool {
			switch kind {
			case "Chains":
				return registry.ChainRegistry().IsRegistered(name)
			case "Authers":
				return registry.AutherRegistry().IsRegistered(name)
			default:
				return registry.TrafficLimiterRegistry().IsRegistered(name)
			}
		}
		rep := &WebSocketReporter{}
		add := func() error {
			switch kind {
			case "Chains":
				return rep.handleAddChain(map[string]any{"name": name})
			case "Authers":
				return rep.handleAddAuther(map[string]any{"name": name})
			default:
				return rep.handleAddLimiter(map[string]any{"name": name, "limits": []string{"$ 1MB 1MB"}})
			}
		}
		remove := func() error {
			switch kind {
			case "Chains":
				return rep.handleDeleteChain(map[string]any{"chain": name})
			case "Authers":
				return rep.handleDeleteAuther(map[string]any{"auther": name})
			default:
				return rep.handleDeleteLimiter(map[string]any{"limiter": name})
			}
		}
		breakSave := func() {
			t.Helper()
			if err := os.Mkdir("gost.json", 0700); err != nil {
				t.Fatal(err)
			}
		}
		restore := func() {
			t.Helper()
			if err := os.Remove("gost.json"); err != nil {
				t.Fatal(err)
			}
		}
		breakSave()
		if persistAuxiliary("Add"+kind, add) == nil || installed() {
			t.Fatal("failed add", kind)
		}
		restore()
		if err := persistAuxiliary("Add"+kind, add); err != nil || !installed() {
			t.Fatal("retry add", kind, err)
		}
		restore()
		breakSave()
		if kind != "Authers" {
			before := config.Global()
			update := func() error {
				if kind == "Limiters" {
					return rep.handleUpdateLimiter(map[string]any{"limiter": name, "data": map[string]any{"name": name, "limits": []string{"$ 2MB 2MB"}}})
				}
				return rep.handleUpdateChain(map[string]any{"chain": name, "data": map[string]any{"name": name, "metadata": map[string]any{"test": true}}})
			}
			if persistAuxiliary("Update"+kind, update) == nil || !reflect.DeepEqual(before, config.Global()) || !installed() {
				t.Fatal("failed replacement changed previous state", kind)
			}
		}
		if persistAuxiliary("Delete"+kind, remove) == nil || !installed() {
			t.Fatal("failed delete", kind)
		}
		restore()
		if err := persistAuxiliary("Delete"+kind, remove); err != nil || installed() {
			t.Fatal("retry delete", kind, err)
		}
		restore()
	}
}

func TestReloadAndSavedLimiterUseOneOrder(t *testing.T) {
	cwd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	defer os.Chdir(cwd)
	for _, first := range []string{"reload", "save"} {
		t.Run(first, func(t *testing.T) {
			if err := os.Chdir(t.TempDir()); err != nil {
				t.Fatal(err)
			}
			defer os.Chdir(cwd)
			logger.SetDefault(xlogger.NewLogger())
			config.Set(&config.Config{})
			if err := saveConfig(); err != nil {
				t.Fatal(err)
			}
			parser.Init(parser.Args{CfgFile: "gost.json"})
			const name = "saved-through-reload"
			defer registry.TrafficLimiterRegistry().Unregister(name)
			reporter := &WebSocketReporter{}
			save := func() error {
				return persistAuxiliary("AddLimiters", func() error {
					return reporter.handleAddLimiter(map[string]any{"name": name, "limits": []string{"$ 1MB 1MB"}})
				})
			}
			if first == "save" {
				if err := save(); err != nil {
					t.Fatal(err)
				}
				if _, _, err := loader.Reload(parser.Parse); err != nil {
					t.Fatal(err)
				}
			} else {
				read, proceed := make(chan struct{}), make(chan struct{})
				reloaded, saved := make(chan error, 1), make(chan error, 1)
				go func() {
					_, _, err := loader.Reload(func() (*config.Config, error) {
						cfg, err := parser.Parse()
						close(read)
						<-proceed
						return cfg, err
					})
					reloaded <- err
				}()
				<-read
				attempt := make(chan struct{})
				go func() { close(attempt); saved <- save() }()
				<-attempt
				select {
				case <-saved:
					close(proceed)
					<-reloaded
					t.Fatal("a save finished while reload still held its disk snapshot")
				case <-time.After(100 * time.Millisecond):
				}
				close(proceed)
				if err := <-reloaded; err != nil {
					t.Fatal(err)
				}
				if err := <-saved; err != nil {
					t.Fatal(err)
				}
			}
			data, err := os.ReadFile("gost.json")
			if err != nil {
				t.Fatal(err)
			}
			var disk config.Config
			if err := json.Unmarshal(data, &disk); err != nil {
				t.Fatal(err)
			}
			mem := config.Global().Limiters
			if len(disk.Limiters) != 1 || disk.Limiters[0].Name != name || len(mem) != 1 || mem[0].Name != name || !registry.TrafficLimiterRegistry().IsRegistered(name) {
				t.Fatal("acknowledged limiter missing after reload")
			}
		})
	}
}
