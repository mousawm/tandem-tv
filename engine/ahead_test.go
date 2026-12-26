package main

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/anacrolix/torrent/metainfo"
)

// The next episode's beginning and end are loaded, but only while the one that's playing has plenty.
func TestNextEpisodeWaitsItsTurn(t *testing.T) {
	info := metainfo.Info{Name: "Show", PieceLength: 256 << 10, Files: []metainfo.FileInfo{{Path: []string{"e1.mp4"}, Length: 16 * mb}, {Path: []string{"e2.mp4"}, Length: 24 * mb}}}
	data, e, tor, _ := testTorrent(t, map[string]bool{"127.0.0.6": false}, info)
	it := e.find(tor.InfoHash())
	mux := http.NewServeMux()
	mux.HandleFunc("POST /ahead/{hash}/{file}", e.ahead)
	mux.HandleFunc("GET /stream/{hash}/{file}", e.stream)
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	second := tor.Files()[1]
	held := func(from, to int64) bool {
		_, a := e.held(it, second, from)
		return a >= to-from
	}

	// Someone watches the first episode and nothing of it is ready.
	it.mu.Lock()
	it.playFile = 0
	it.mu.Unlock()
	r, err := http.Post(srv.URL+"/ahead/"+tor.InfoHash().HexString()+"/1", "", nil)
	if err != nil || r.StatusCode != 200 {
		t.Fatal(err, r)
	}
	r.Body.Close()
	time.Sleep(1500 * time.Millisecond)
	if st := tor.Stats(); st.BytesReadUsefulData.Int64() > 0 {
		t.Fatalf("loaded %d bytes while the film needed them", st.BytesReadUsefulData.Int64())
	}

	it.mu.Lock()
	it.playFile = -1
	it.mu.Unlock()
	want := aheadSize(32 * mb)
	for end := time.Now().Add(15 * time.Second); !held(0, want) || !held(22*mb, 24*mb); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("the next episode was never loaded")
		}
	}
	if held(want+2*mb, want+4*mb) {
		t.Fatal("more was loaded than asked for")
	}

	// It then plays from there, whole.
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", srv.URL+"/stream/"+tor.InfoHash().HexString()+"/1", nil)
	r, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	got, err := io.ReadAll(r.Body)
	if err != nil || string(got) != string(data[16*mb:]) {
		t.Fatalf("the episode didn't arrive whole: %d bytes, %v", len(got), err)
	}
	e.dropAhead(nil)
	if e.next != nil {
		t.Fatal("it was never let go")
	}
}
