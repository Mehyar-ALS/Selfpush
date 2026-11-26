package app

import (
	"bytes"
	"crypto/subtle"
	"html/template"
	"log/slog"
	"net/http"
)

const (
	deliveryTestItemID = "ZGVsaXZlcnktdGVzdC0wMQ"
	deliveryTestToken  = "selfpush-delivery-spike-test-token-not-secret"
)

var deliveryTemplate = template.Must(template.ParseFS(assets, "web/delivery.html"))

func registerDeliveryTest(mux *http.ServeMux, logger *slog.Logger) {
	mux.HandleFunc("GET /delivery-test", func(w http.ResponseWriter, r *http.Request) {
		var body bytes.Buffer
		err := deliveryTemplate.Execute(&body, struct {
			Name   string
			ItemID string
			Token  string
		}{DisplayName, deliveryTestItemID, deliveryTestToken})
		if err != nil {
			logger.Error("render delivery test page", "error", err)
			http.Error(w, "Unable to render delivery test page", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src https:; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
		w.Write(body.Bytes())
	})
	mux.HandleFunc("GET /delivery-test.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		http.ServeFileFS(w, r, assets, "web/delivery-test.js")
	})
	mux.HandleFunc("GET /v1/items/"+deliveryTestItemID, func(w http.ResponseWriter, r *http.Request) {
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+deliveryTestToken)) != 1 {
			w.Header().Set("WWW-Authenticate", `Bearer realm="delivery-test"`)
			writeJSON(w, http.StatusUnauthorized, map[string]any{
				"error": map[string]string{"code": "UNAUTHORIZED", "message": "Delivery test token required"},
			})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{
			"id":    deliveryTestItemID,
			"title": "Delivery check",
			"body":  "Synthetic item fetched after wake",
		})
	})
}
