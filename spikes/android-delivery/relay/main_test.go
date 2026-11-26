package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestCreateAndFetchItemRequiresToken(t *testing.T) {
	r := &relay{token: "test-token-with-at-least-32-characters", items: make(map[string]item)}
	server := httptest.NewServer(r.routes())
	defer server.Close()

	body := []byte(`{"title":"Test link","body":"https://example.test/"}`)
	request, err := http.NewRequest(http.MethodPost, server.URL+"/v1/items", bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+r.token)
	request.Header.Set("Content-Type", "application/json")

	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusCreated {
		t.Fatalf("create status = %d, want %d", response.StatusCode, http.StatusCreated)
	}

	var created item
	if err := json.NewDecoder(response.Body).Decode(&created); err != nil {
		t.Fatal(err)
	}
	if len(created.ID) != 22 || created.Title != "Test link" {
		t.Fatalf("unexpected created item: %#v", created)
	}

	fetch, err := http.NewRequest(http.MethodGet, server.URL+"/v1/items/"+created.ID, nil)
	if err != nil {
		t.Fatal(err)
	}
	fetch.Header.Set("Authorization", "Bearer "+r.token)
	fetched, err := http.DefaultClient.Do(fetch)
	if err != nil {
		t.Fatal(err)
	}
	defer fetched.Body.Close()
	if fetched.StatusCode != http.StatusOK {
		t.Fatalf("fetch status = %d, want %d", fetched.StatusCode, http.StatusOK)
	}

	var received item
	if err := json.NewDecoder(fetched.Body).Decode(&received); err != nil {
		t.Fatal(err)
	}
	if received.ID != created.ID || received.Body != "https://example.test/" {
		t.Fatalf("unexpected fetched item: %#v", received)
	}
}

func TestItemEndpointsRejectMissingToken(t *testing.T) {
	r := &relay{token: "test-token-with-at-least-32-characters", items: make(map[string]item)}
	server := httptest.NewServer(r.routes())
	defer server.Close()

	response, err := http.Post(server.URL+"/v1/items", "application/json", bytes.NewBufferString(`{"title":"test"}`))
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusUnauthorized {
		t.Fatalf("status = %d, want %d", response.StatusCode, http.StatusUnauthorized)
	}
}
