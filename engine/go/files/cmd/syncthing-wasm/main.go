//go:build wasip1

/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Command syncthing-wasm is the entry point the Android app uses in place of cmd/syncthing, which is
// mostly about things that do not apply: command line options, upgrades, signals and monitoring.
//
// The host configures it through the environment. STHOMEDIR is where to keep the configuration and
// database, and STGUIADDRESS and STGUIAPIKEY are Syncthing's own. STDEVICENAME and STGUIPASSWORD only
// apply until the configuration has a name and a password. It is stopped through the REST API, and
// exits with one of Syncthing's usual status codes.
package main

import (
	"context"
	"log/slog"
	"os"
	"time"

	"github.com/thejerf/suture/v4"

	"github.com/syncthing/syncthing/internal/slogutil"
	"github.com/syncthing/syncthing/lib/build"
	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/events"
	"github.com/syncthing/syncthing/lib/locations"
	"github.com/syncthing/syncthing/lib/rand"
	"github.com/syncthing/syncthing/lib/svcutil"
	"github.com/syncthing/syncthing/lib/syncthing"
)

// These are the defaults in cmd/syncthing.
const (
	dbMaintenanceInterval = 8 * time.Hour
	dbDeleteRetention     = 10920 * time.Hour
)

func main() {
	status, err := run(context.Background())
	if err != nil {
		slog.Error("Syncthing failed", slogutil.Error(err))
		status = svcutil.ExitError
	}
	os.Exit(status.AsInt())
}

func run(ctx context.Context) (svcutil.ExitStatus, error) {
	slog.InfoContext(ctx, build.LongVersion) //nolint:sloglint

	home := os.Getenv("STHOMEDIR")
	for _, base := range []locations.BaseDirEnum{locations.ConfigBaseDir, locations.DataBaseDir} {
		if err := locations.SetBaseDir(base, home); err != nil {
			return 0, err
		}
	}
	if err := syncthing.EnsureDir(home, 0o700); err != nil {
		return 0, err
	}

	cert, err := syncthing.LoadOrGenerateCertificate(locations.Get(locations.CertFile), locations.Get(locations.KeyFile))
	if err != nil {
		return 0, err
	}

	early := suture.New("early", svcutil.SpecWithDebugLogger())
	early.ServeBackground(ctx)
	evLogger := events.NewLogger()
	early.Add(evLogger)

	// Don't probe for free ports: the host chooses the GUI's, and the other one ought to be the
	// standard one, as that is what a user will have opened in a firewall.
	cfg, err := syncthing.LoadConfigAtStartup(locations.Get(locations.ConfigFile), cert, evLogger, false, true)
	if err != nil {
		return 0, err
	}
	early.Add(cfg)
	if err := applyDefaults(cfg); err != nil {
		return 0, err
	}
	cfg.Subscribe(watchingDisabler{cfg})

	db, err := syncthing.OpenDatabase(locations.Get(locations.Database), dbDeleteRetention)
	if err != nil {
		return 0, err
	}
	app, err := syncthing.New(cfg, db, evLogger, cert, syncthing.Options{
		NoUpgrade:             true,
		DBMaintenanceInterval: dbMaintenanceInterval,
	})
	if err != nil {
		return 0, err
	}
	if err := app.Start(); err != nil {
		return 0, err
	}
	status := app.Wait()
	if status == svcutil.ExitError {
		return status, app.Error()
	}
	// Anything else also has an error, which is that somebody asked it to stop.
	return status, nil
}

// applyDefaults fills in what Syncthing leaves for the user to do, or cannot find out for itself.
func applyDefaults(wrapper config.Wrapper) error {
	var err error
	waiter, modifyErr := wrapper.Modify(func(cfg *config.Configuration) {
		// Syncthing calls a new device after its host, and WASI has only this to say about that.
		hostname, _ := os.Hostname()
		if self, i, ok := cfg.Device(wrapper.MyID()); ok && self.Name == hostname {
			if name := os.Getenv("STDEVICENAME"); name != "" {
				cfg.Devices[i].Name = name
			}
		}

		disableWatching(cfg)

		// Every app on the device can connect to the loopback address, and without a password
		// Syncthing would trust them all.
		if !cfg.GUI.IsAuthEnabled() {
			password := os.Getenv("STGUIPASSWORD")
			if password == "" {
				password = rand.String(32)
			}
			cfg.GUI.User = "syncthing"
			err = cfg.GUI.SetPassword(password)
		}
	})
	if modifyErr != nil {
		return modifyErr
	}
	waiter.Wait()
	if err != nil {
		return err
	}
	return wrapper.Save()
}

// disableWatching stops Syncthing from watching folders for changes, which it cannot do here. It
// scans them each time that it starts, so has little need to. Leaving it to try and fail is worse
// than untidy, as it scans everything again after each failure.
//
// It returns whether there was anything to change.
func disableWatching(cfg *config.Configuration) bool {
	changed := cfg.Defaults.Folder.FSWatcherEnabled
	cfg.Defaults.Folder.FSWatcherEnabled = false
	for i := range cfg.Folders {
		changed = changed || cfg.Folders[i].FSWatcherEnabled
		cfg.Folders[i].FSWatcherEnabled = false
	}
	return changed
}

// watchingDisabler does the same whenever the configuration changes. The web GUI turns watching on
// when the user chooses the type of a folder, whatever the default is.
type watchingDisabler struct {
	cfg config.Wrapper
}

func (d watchingDisabler) CommitConfiguration(_, to config.Configuration) bool {
	// Copied, because everybody else who hears of the change has the same slice of folders.
	to = to.Copy()
	if disableWatching(&to) {
		// Not here, as this change has to finish before there can be another.
		go func() {
			waiter, err := d.cfg.Modify(func(cfg *config.Configuration) { disableWatching(cfg) })
			if err != nil {
				slog.Warn("Failed to turn off watching for changes", slogutil.Error(err))
				return
			}
			waiter.Wait()
			if err := d.cfg.Save(); err != nil {
				slog.Warn("Failed to save the configuration", slogutil.Error(err))
			}
		}()
	}
	return true
}

func (watchingDisabler) String() string {
	return "watchingDisabler"
}
