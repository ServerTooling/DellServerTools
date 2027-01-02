package setup

import (
	"strings"
	"testing"
)

func TestPagesCarryTheFavicon(t *testing.T) {
	if !strings.Contains(head, `<link rel="icon" href="data:image/svg+xml,%3Csvg `) {
		t.Fatal("setup page head has no inline SVG favicon")
	}
	// Inside the attribute's double quotes the SVG must use single quotes only.
	if strings.Contains(favicon, `"`) {
		t.Fatal("favicon would end the href attribute early")
	}
}
