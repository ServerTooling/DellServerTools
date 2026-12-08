package setup

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pairing"
)

// The GitHub runner manager's API is the same as pve-runners', reached differently: tailscale serve
// shares the loopback listener on the tailnet, and the app signs each request with the secret it paired
// with (linux-agent/API.md describes the scheme; internal/pairing implements it).

// ownerTTL is how long the Tailscale owner login is cached.
const ownerTTL = time.Minute

func apiCodeError(w http.ResponseWriter, status int, code, msg string) {
	apiJSON(w, status, map[string]string{"error": msg, "code": code})
}

// tailscaleOwner accepts only requests tailscale serve forwarded (peer on loopback) for this machine's
// owner. tailscale serve sets Tailscale-User-Login itself and drops one a client sent.
func (s *Server) tailscaleOwner(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if ip := net.ParseIP(host); err != nil || ip == nil || !ip.IsLoopback() {
		return false
	}
	login := r.Header.Get("Tailscale-User-Login")
	if login == "" || s.Service.Owner == nil {
		return false
	}
	s.mu.Lock()
	owner, until := s.owner, s.ownerUntil
	s.mu.Unlock()
	if owner == "" || time.Now().After(until) {
		o, err := s.Service.Owner(r.Context())
		if err != nil || o == "" {
			slog.Warn("can't read the Tailscale owner", "err", err)
			return false
		}
		owner = o
		s.mu.Lock()
		s.owner, s.ownerUntil = o, time.Now().Add(ownerTTL)
		s.mu.Unlock()
	}
	return strings.EqualFold(login, owner)
}

func (s *Server) signedAPI(mux *http.ServeMux) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if r.Method == http.MethodPost && r.URL.Path == "/api/v1/pair" {
			s.apiPair(w, r)
			return
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, apiMaxBody))
		if err != nil {
			apiCodeError(w, http.StatusRequestEntityTooLarge, "too_large", "body too large")
			return
		}
		if _, err := s.Service.Signed.Verify(r, body); err != nil {
			var pe *pairing.Error
			if errors.As(err, &pe) {
				time.Sleep(s.Service.FailDelay)
				apiCodeError(w, pe.Status, pe.Code, pe.Msg)
				return
			}
			apiCodeError(w, http.StatusInternalServerError, "internal", err.Error())
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(body))
		mux.ServeHTTP(w, r)
	})
}

func (s *Server) info() map[string]any {
	out := map[string]any{"apiVersion": 1, "kind": "gh-runner-manager", "hostId": s.Cfg.HostID}
	if s.Service.Info != nil {
		for k, v := range s.Service.Info() {
			out[k] = v
		}
	}
	return out
}

func (s *Server) apiInfo(w http.ResponseWriter, _ *http.Request) { apiJSON(w, http.StatusOK, s.info()) }

func (s *Server) apiPair(w http.ResponseWriter, r *http.Request) {
	var body struct {
		DeviceName string `json:"deviceName"`
		Secret     string `json:"secret"`
		Code       string `json:"code"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&body); err != nil {
		apiCodeError(w, http.StatusBadRequest, "bad_request", "expected {\"deviceName\", \"secret\", \"code\"}")
		return
	}
	if err := s.Service.Signed.Pair(body.DeviceName, body.Secret, body.Code); err != nil {
		var pe *pairing.Error
		if errors.As(err, &pe) {
			apiCodeError(w, pe.Status, pe.Code, pe.Msg)
			return
		}
		apiCodeError(w, http.StatusInternalServerError, "internal", err.Error())
		return
	}
	slog.Info("paired a device", "device", body.DeviceName)
	out := s.info()
	out["device"] = body.DeviceName
	apiJSON(w, http.StatusOK, out)
}
