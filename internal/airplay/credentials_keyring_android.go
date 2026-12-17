//go:build android

package airplay

import "fmt"

// NewKeyringBackend reports that desktop Secret Service keyrings are
// unavailable on Android; Android clients persist credentials via NewCredentialStore.
func NewKeyringBackend() (CredentialBackend, error) {
	return nil, fmt.Errorf("system keyring backend is not supported on android; use file credential store")
}
