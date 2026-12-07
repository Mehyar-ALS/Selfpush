// Command loadgen sends one request over and over from c workers for a fixed
// time and prints JSON: requests per second, latency percentiles and the
// status codes seen. Benchmark use only.
package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"io"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"time"
)

type headers []string

func (h *headers) String() string     { return strings.Join(*h, ", ") }
func (h *headers) Set(v string) error { *h = append(*h, v); return nil }

func main() {
	url := flag.String("url", "", "target URL")
	method := flag.String("method", "GET", "HTTP method")
	body := flag.String("body", "", "request body")
	conc := flag.Int("c", 1, "concurrent workers")
	dur := flag.Duration("d", 5*time.Second, "how long to run")
	var hs headers
	flag.Var(&hs, "H", "header, as Name: value (repeatable)")
	flag.Parse()

	client := &http.Client{Transport: &http.Transport{MaxIdleConnsPerHost: *conc, DisableCompression: true}}
	deadline := time.Now().Add(*dur)
	var mu sync.Mutex
	var lat []time.Duration
	status := map[int]int{}
	errs := 0
	var wg sync.WaitGroup
	start := time.Now()
	for range *conc {
		wg.Go(func() {
			var mine []time.Duration
			seen := map[int]int{}
			bad := 0
			for time.Now().Before(deadline) {
				req, _ := http.NewRequest(*method, *url, bytes.NewReader([]byte(*body)))
				for _, h := range hs {
					k, v, _ := strings.Cut(h, ":")
					req.Header.Set(strings.TrimSpace(k), strings.TrimSpace(v))
				}
				t := time.Now()
				resp, err := client.Do(req)
				if err != nil {
					bad++
					continue
				}
				io.Copy(io.Discard, resp.Body)
				resp.Body.Close()
				mine = append(mine, time.Since(t))
				seen[resp.StatusCode]++
			}
			mu.Lock()
			lat = append(lat, mine...)
			for k, v := range seen {
				status[k] += v
			}
			errs += bad
			mu.Unlock()
		})
	}
	wg.Wait()
	elapsed := time.Since(start)
	slices.Sort(lat)
	pct := func(p float64) float64 {
		if len(lat) == 0 {
			return 0
		}
		return float64(lat[int(float64(len(lat)-1)*p)].Microseconds()) / 1000
	}
	json.NewEncoder(os.Stdout).Encode(map[string]any{
		"requests": len(lat), "errors": errs, "rps": float64(len(lat)) / elapsed.Seconds(),
		"p50_ms": pct(0.50), "p90_ms": pct(0.90), "p99_ms": pct(0.99), "status": status,
	})
}
