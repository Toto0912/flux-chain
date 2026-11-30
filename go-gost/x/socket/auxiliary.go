package socket

import (
	"errors"
	"reflect"
	"strings"

	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/servicestate"
)

// Repair just the names changed by this command. Reparse the old definition since
// unregistering a runtime object may have closed it.
func undoChanges[T any](old, current []*T, name func(*T) string, remove func(string) error, add func(T) error) error {
	previous := make(map[string]*T)
	active := make(map[string]*T)
	for _, c := range old {
		previous[name(c)] = c
	}
	for _, c := range current {
		active[name(c)] = c
	}
	var failures []error
	for n, c := range active {
		if !reflect.DeepEqual(c, previous[n]) {
			failures = append(failures, remove(n))
		}
	}
	for n, c := range previous {
		if !reflect.DeepEqual(c, active[n]) {
			failures = append(failures, add(*c))
		}
	}
	return errors.Join(failures...)
}

func persistAuxiliary(kind string, change func() error) error {
	return servicestate.WithConfigLock(func() error {
		old := config.Global()
		if err := change(); err != nil {
			return err
		}
		err := saveConfig()
		if err == nil {
			return nil
		}
		current := config.Global()
		var undo error
		switch {
		case strings.HasSuffix(kind, "Limiters"):
			undo = undoChanges(old.Limiters, current.Limiters, func(c *config.LimiterConfig) string { return c.Name },
				func(n string) error { return deleteLimiter(deleteLimiterRequest{Limiter: n}) },
				func(c config.LimiterConfig) error { return createLimiter(createLimiterRequest{Data: c}) })
		case strings.HasSuffix(kind, "Chains"):
			undo = undoChanges(old.Chains, current.Chains, func(c *config.ChainConfig) string { return c.Name },
				func(n string) error { return deleteChain(deleteChainRequest{Chain: n}) },
				func(c config.ChainConfig) error { return createChain(createChainRequest{Data: c}) })
		case strings.HasSuffix(kind, "Authers"):
			undo = undoChanges(old.Authers, current.Authers, func(c *config.AutherConfig) string { return c.Name },
				func(n string) error { return deleteAuther(deleteAutherRequest{Auther: n}) },
				func(c config.AutherConfig) error { return createAuther(createAutherRequest{Data: c}) })
		}
		return errors.Join(err, undo)
	})
}
