package config

import (
	"io"
	"os"
	"path/filepath"
	"sync"
)

var saveMu sync.Mutex

func Save(path, format string) error {
	saveMu.Lock()
	defer saveMu.Unlock()
	snapshot := Global()
	return AtomicWrite(path, func(w io.Writer) error { return snapshot.Write(w, format) })
}

// AtomicWrite publishes a complete private file only after encoding and sync succeed.
func AtomicWrite(path string, write func(io.Writer) error) error {
	f, err := os.CreateTemp(filepath.Dir(path), "."+filepath.Base(path)+"-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if err = write(f); err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(f.Name(), path)
}
