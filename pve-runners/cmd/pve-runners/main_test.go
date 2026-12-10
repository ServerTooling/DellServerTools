package main

import (
	"context"
	"errors"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// cliOnly are commands with no button, and why.
var cliOnly = map[string]string{
	"setup":           "the page itself; the service page connects GitHub Apps the same way",
	"run":             "the service the page runs in",
	"version":         "shown in the status at the top of the page",
	"status":          "the top of the page",
	"config init":     "the service needs a config to start",
	"config validate": "every save validates",
}

// Everything the CLI can do should be doable from the settings page; a new command needs a button
// or a reason here.
func TestEveryCommandIsOnTheSettingsPage(t *testing.T) {
	everyCommandHasAButton(t, "pve-runners", usage)
}

// pcCLIOnly are the GitHub runner manager's own commands with no button.
var pcCLIOnly = map[string]string{
	"pair":           "pairing is how the app gets access in the first place",
	"devices list":   "a lost phone must be revocable without the app",
	"devices revoke": "a lost phone must be revocable without the app",
	"probe":          "its result is a warning in the status at the top",
}

func TestEveryManagerCommandIsInTheApp(t *testing.T) {
	pc = true
	t.Cleanup(func() { pc = false })
	for k, v := range pcCLIOnly {
		cliOnly[k] = v
	}
	t.Cleanup(func() {
		for k := range pcCLIOnly {
			delete(cliOnly, k)
		}
	})
	everyCommandHasAButton(t, managerName, pcUsage)
	var busy atomic.Bool
	for _, a := range webActions("/nonexistent/config.yaml", &busy) {
		if a.Name == "template-prepare" {
			t.Error("a PC has no templates to prepare")
		}
	}
}

func everyCommandHasAButton(t *testing.T, bin, usage string) {
	buttons := map[string]bool{}
	var busy atomic.Bool
	for _, a := range webActions("/nonexistent/config.yaml", &busy) {
		if buttons[a.Name] {
			t.Errorf("two actions named %s", a.Name)
		}
		buttons[a.Name] = true
		if a.Run == nil || a.Label == "" {
			t.Errorf("action %s needs a label and a Run", a.Name)
		}
	}
	line := regexp.MustCompile(`(?m)^  ` + bin + ` ([a-z]+)(?: ([a-z|]+))?`)
	for _, m := range line.FindAllStringSubmatch(usage, -1) {
		cmd, subs := m[1], strings.Split(m[2], "|")
		for _, sub := range subs {
			name := strings.TrimSpace(cmd + " " + sub)
			if cliOnly[name] != "" {
				continue
			}
			switch name {
			case "update":
				name = "update-check"
			case "config show":
				name = "config-show"
			}
			if id := strings.ReplaceAll(name, " ", "-"); !buttons[id] {
				t.Errorf("`%s %s` has no button on the settings page", bin, name)
			}
		}
	}
	if !buttons["update-now"] {
		t.Errorf("`%s update --now` has no button on the settings page", bin)
	}
}

// Image work and updates must not overlap the run loop's own image sync.
func TestImageButtonsWaitForTheRunLoopsSync(t *testing.T) {
	var busy atomic.Bool
	busy.Store(true)
	for _, a := range webActions("/nonexistent/config.yaml", &busy) {
		if a.Name != "images-pull" && a.Name != "images-prune" {
			continue
		}
		err := a.Run(context.Background(), &strings.Builder{}, nil)
		if err == nil || !strings.Contains(err.Error(), "already running") {
			t.Errorf("%s while a sync runs: %v", a.Name, err)
		}
	}
	if !busy.Load() {
		t.Fatal("a refused action released the run loop's guard")
	}
}

func TestRestartUnderway(t *testing.T) {
	if err := exec.Command("sh", "-c", "kill -TERM $$").Run(); !restartUnderway(err) {
		t.Fatalf("a SIGTERM'd systemctl means the restart is underway: %v", err)
	}
	if err := exec.Command("sh", "-c", "exit 1").Run(); restartUnderway(err) {
		t.Fatal("a failed systemctl is a failure")
	}
	if restartUnderway(errors.New("not started")) {
		t.Fatal("other errors are failures")
	}
}

// The app draws one runner card for Proxmox and the PC from these rows: tags carry the job, usage the meters.
func TestStatusRowCarriesTagsAndUsage(t *testing.T) {
	g := pve.Guest{VMID: 9000, Name: "gh-mypc-default-9000", Status: "running",
		RawTags: "gh-runner;owner-example-org;pool-default;repo-example-repo;run-42", CPU: 0.25, MaxCPU: 4,
		Mem: 1 << 30, MaxMem: 8 << 30}
	r := statusRow(g)
	if r.Pool != "default" || r.Owner != "example-org" || r.Cores != 1 || r.Mem != 1<<30 || r.MaxMem != 8<<30 {
		t.Fatalf("row %+v", r)
	}
	if want := []string{"gh-runner", "owner-example-org", "pool-default", "repo-example-repo", "run-42"}; !slices.Equal(r.Tags, want) {
		t.Fatalf("tags %v", r.Tags)
	}
}
