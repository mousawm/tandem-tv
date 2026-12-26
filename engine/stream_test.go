package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
	"golang.org/x/time/rate"
)

// memStore seeds fixed data, optionally damaging every nth read after the client has verified it.
type memStore struct {
	data []byte
	bad  bool
}
type memPiece struct {
	s   *memStore
	off int64
}

func (s *memStore) OpenTorrent(context.Context, *metainfo.Info, metainfo.Hash) (storage.TorrentImpl, error) {
	return storage.TorrentImpl{Piece: func(p metainfo.Piece) storage.PieceImpl { return memPiece{s, p.Offset()} }, Close: func() error { return nil }}, nil
}
func (p memPiece) ReadAt(b []byte, off int64) (int, error) {
	n := copy(b, p.s.data[p.off+off:])
	if p.s.bad && off == 0 {
		b[n/2] ^= 0xff
	}
	return n, nil
}
func (memPiece) WriteAt(b []byte, _ int64) (int, error) { return len(b), nil }
func (memPiece) MarkComplete() error                    { return nil }
func (memPiece) MarkNotComplete() error                 { return nil }
func (memPiece) Completion() storage.Completion         { return storage.Completion{Ok: true, Complete: true} }

func testClient(t *testing.T, host string, s storage.ClientImpl) *torrent.Client {
	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage, cfg.ListenPort, cfg.NoDHT, cfg.DisableTrackers, cfg.Seed = s, 0, true, true, true
	cfg.NoDefaultPortForwarding, cfg.DisableIPv6, cfg.DisableWebtorrent = true, true, true
	cfg.ListenHost = func(string) string { return host }
	cfg.DropDuplicatePeerIds = true
	c, err := torrent.NewClient(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

// testStream serves an 8 MB film from a torrent with one seeder per address; true means it sends damaged data.
func testStream(t *testing.T, seeders map[string]bool) (data []byte, e *engine, tor *torrent.Torrent, url string) {
	return testTorrent(t, seeders, metainfo.Info{Name: "film.mp4", PieceLength: 256 << 10, Length: 8 * mb})
}

func testTorrent(t *testing.T, seeders map[string]bool, info metainfo.Info) (data []byte, e *engine, tor *torrent.Torrent, url string) {
	data = make([]byte, info.TotalLength())
	rand.Read(data)
	if err := info.GeneratePieces(func(f metainfo.FileInfo) (io.ReadCloser, error) { 
		var at int64
		for _, g := range info.UpvertedFiles() {
			if strings.Join(g.Path, "/") == strings.Join(f.Path, "/") {
				break
			}
			at += g.Length
		}
		return io.NopCloser(bytes.NewReader(data[at : at+f.Length])), nil
	}); err != nil {
		t.Fatal(err)
	}
	raw, _ := bencode.Marshal(info)
	mi := &metainfo.MetaInfo{InfoBytes: raw}

	store := newRollingStore(t.TempDir(), false, 32*mb)
	client := testClient(t, "127.0.0.1", store)
	e = &engine{client: client, store: store, items: map[metainfo.Hash]*item{}, up: rate.NewLimiter(rate.Inf, 1), down: rate.NewLimiter(rate.Inf, 1)}
	store.evicted = e.onEvicted
	tor, _ = client.AddTorrent(mi)
	e.items[tor.InfoHash()] = &item{t: tor, playFile: -1, lastAt: time.Now()}
	// Separate addresses, because a peer caught sending damaged data has its address banned.
	for host, bad := range seeders {
		seeder := testClient(t, host, &memStore{data, bad})
		if _, err := seeder.AddTorrent(mi); err != nil {
			t.Fatal(err)
		}
		tor.AddClientPeer(seeder)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /stream/{hash}/{file}", e.stream)
	mux.HandleFunc("DELETE /torrent/{hash}", e.remove)
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	return data, e, tor, srv.URL
}

// Streams the film through a 32 MB buffer from one honest peer and one that sends damaged data.
func TestDamagedDataNeverReachesThePlayer(t *testing.T) {
	data, _, tor, url := testStream(t, map[string]bool{"127.0.0.2": true, "127.0.0.3": false})
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", url+"/stream/"+tor.InfoHash().HexString()+"/0", nil)
	r, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	got, err := io.ReadAll(r.Body)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, data) {
		for i := range got {
			if got[i] != data[i] {
				t.Fatalf("wrong byte at %d of %d", i, len(data))
			}
		}
		t.Fatalf("got %d of %d bytes", len(got), len(data))
	}
	st := tor.Stats()
	t.Logf("pieces rejected by hash check: %d", st.PiecesDirtiedBad.Int64())
}

// A player that's still connected, such as Kodi in the background, is cut off once the film is let go.
func TestLettingGoEndsOpenStreams(t *testing.T) {
	data, _, tor, url := testStream(t, map[string]bool{"127.0.0.4": false})
	tor.DownloadAll()
	for end := time.Now().Add(15 * time.Second); tor.BytesMissing() > 0; time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("the film never finished downloading")
		}
	}
	hash := tor.InfoHash().HexString()
	r, err := http.Get(url + "/stream/" + hash + "/0")
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	if _, err := io.CopyN(io.Discard, r.Body, 64<<10); err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequest("DELETE", url+"/torrent/"+hash, nil)
	if d, err := http.DefaultClient.Do(req); err != nil || d.StatusCode != 200 {
		t.Fatal("couldn't let go of the film", err)
	}
	n, err := io.Copy(io.Discard, r.Body)
	if err == nil {
		t.Fatalf("all %d bytes arrived after the film was let go", len(data))
	}
	t.Logf("cut off after another %d of %d bytes", n, len(data))
}

// Another device at home can read the film it was given, from any point, and nothing else.
func TestLanAddressServesOnlyItsFilm(t *testing.T) {
	data, e, tor, _ := testStream(t, map[string]bool{"127.0.0.2": false})
	open := func() string {
		w, r := httptest.NewRecorder(), httptest.NewRequest("POST", "/", nil)
		r.SetPathValue("hash", tor.InfoHash().HexString())
		r.SetPathValue("file", "0")
		e.openLan(w, r)
		var o struct {
			Port int
			Path string
		}
		if err := json.Unmarshal(w.Body.Bytes(), &o); err != nil || o.Port == 0 {
			t.Fatal(w.Body.String(), err)
		}
		return fmt.Sprintf("http://127.0.0.1:%d%s", o.Port, o.Path)
	}
	url := open()
	if !strings.HasSuffix(url, "/film.mp4") {
		t.Error("the address should end like the file:", url)
	}
	q, _ := http.NewRequest("GET", url, nil)
	q.Header.Set("Range", "bytes=5000000-5000999")
	res, err := http.DefaultClient.Do(q)
	if err != nil {
		t.Fatal(err)
	}
	got, _ := io.ReadAll(res.Body)
	res.Body.Close()
	if res.StatusCode != 206 || !bytes.Equal(got, data[5000000:5001000]) || res.Header.Get("Content-Type") != "video/mp4" || res.Header.Get("Access-Control-Allow-Origin") != "*" {
		t.Error("wrong answer", res.StatusCode, len(got), res.Header)
	}
	for _, bad := range []string{strings.Replace(url, "/film", "x/film", 1), url[:strings.LastIndex(url, "/")] + "/add", url + "/../../torrent/" + tor.InfoHash().HexString()} {
		if res, err := http.Get(bad); err == nil {
			res.Body.Close()
			if res.StatusCode != 404 {
				t.Error(bad, "answered", res.StatusCode)
			}
		}
	}
	if res, err := http.Post(url, "", nil); err != nil || res.StatusCode != 405 {
		t.Error("writing should be refused", err)
	}
	open()
	http.DefaultClient.CloseIdleConnections()
	if res, err := http.Get(url); err == nil {
		t.Error("the old address still answers", res.StatusCode)
	}
	e.shutLan()
}

// Previews only see what's already in the buffer, and looking doesn't start a download.
func TestPeekOnlyShowsWhatIsHeld(t *testing.T) {
	data, e, tor, _ := testStream(t, map[string]bool{"127.0.0.2": false})
	peek := func(at, n int) (int, []byte) {
		w, r := httptest.NewRecorder(), httptest.NewRequest("GET", fmt.Sprintf("/?at=%d&n=%d", at, n), nil)
		r.SetPathValue("hash", tor.InfoHash().HexString())
		r.SetPathValue("file", "0")
		e.peek(w, r)
		return w.Code, w.Body.Bytes()
	}
	const pl = 256 << 10
	if code, _ := peek(5*pl, 100); code != 404 {
		t.Fatal("nothing is held yet, but it answered", code)
	}
	tor.Piece(5).SetPriority(torrent.PiecePriorityNow)
	tor.Piece(6).SetPriority(torrent.PiecePriorityNow)
	for end := time.Now().Add(15 * time.Second); !tor.Piece(5).State().Complete || !tor.Piece(6).State().Complete; time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("the pieces never arrived")
		}
	}
	if code, b := peek(6*pl-50, 100); code != 200 || !bytes.Equal(b, data[6*pl-50:6*pl+50]) {
		t.Error("wrong bytes across two pieces", code, len(b))
	}
	if code, b := peek(7*pl-50, 100); code != 200 || !bytes.Equal(b, data[7*pl-50:7*pl]) {
		t.Error("should stop where the buffer stops", code, len(b))
	}
	if code, _ := peek(20*pl, 100); code != 404 {
		t.Error("answered for a part that isn't held", code)
	}
	if code, _ := peek(len(data), 1); code == 200 {
		t.Error("answered past the end")
	}
	time.Sleep(300 * time.Millisecond)
	if tor.Piece(20).State().Complete {
		t.Error("looking started a download")
	}
}

// A second connection, such as a subtitle add-on taking the film's fingerprint, only gets a little
// of the buffer. The one that's playing gets the rest.
func TestASecondLookDoesNotTakeTheBuffer(t *testing.T) {
	const limit, pl = 1024 * mb, 4 * mb
	if got := reach(limit, 16*mb, 0); got > 4*mb {
		t.Error("right after a jump, only the spot itself should load, not", got/mb, "MB")
	}
	if got := reach(limit, pl, 64<<10); got > 20*mb {
		t.Error("a connection that read 64 KB may load", got/mb, "MB")
	}
	if got := reach(limit, pl, 200*mb); got != limit*70/100 {
		t.Error("the playing connection should fill the buffer, not", got/mb, "MB")
	}
	if got := reach(64*mb, 16*mb, 0); got > 64*mb*70/100 {
		t.Error("more than a small buffer holds:", got/mb)
	}
	data, e, tor, url := testStream(t, map[string]bool{"127.0.0.2": false})
	_ = data
	e.store.setLimit(1024 * mb)
	it := e.items[tor.InfoHash()]
	st := e.store.torrent(tor.InfoHash())
	play := &follower{it: it, st: st, win: &window{}, length: 4000 * mb, pl: pl, limit: e.store.limit.Load, pos: 2000 * mb, run: 300 * mb}
	look := &follower{it: it, st: st, win: &window{}, length: 4000 * mb, pl: pl, limit: e.store.limit.Load, run: 64 << 10}
	play.moved()
	look.moved()
	if it.playPos != 2000*mb {
		t.Error("the quick look moved the film's place to", it.playPos)
	}
	total := (play.win.to - play.win.from) + (look.win.to - look.win.from)
	if total*pl > limit {
		t.Error("together they claim", total*pl/mb, "MB of", limit/mb)
	}
	_ = url
}

func TestDownloadCalmsDownOnceEnoughIsReady(t *testing.T) {
	e := &engine{store: newRollingStore("", true, 1024*mb), up: rate.NewLimiter(rate.Inf, 1), down: rate.NewLimiter(rate.Inf, 1)}
	e.setRates(0, 0)
	for _, c := range []struct {
		ahead int64
		kb    int
		want  rate.Limit
	}{{10 * mb, 0, brisk << 10}, {600 * mb, 0, calm << 10}, {600 * mb, 500, 500 << 10}, {10 * mb, 500, 500 << 10}, {600 * mb, 90000, calm << 10}} {
		e.setRates(0, c.kb)
		if e.pace(c.ahead); e.down.Limit() != c.want {
			t.Error(c, "gives", e.down.Limit())
		}
	}
	// A heavy film still loads faster than it's watched.
	e.setRates(0, 0)
	e.used.Store(10 * mb)
	if e.pace(600 * mb); e.down.Limit() != 20*mb {
		t.Error("a heavy film gets", e.down.Limit())
	}
}
