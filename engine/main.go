// Command engine is the torrent side of Tandem. It streams a file out of a torrent over a local
// HTTP address while holding only a rolling window of it.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"mime"
	"net"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"golang.org/x/time/rate"
)

const mb = 1 << 20

type engine struct {
	client *torrent.Client
	store  *rollingStore
	up     *rate.Limiter
	down   *rate.Limiter
	downKB atomic.Int64 // the download limit from Settings
	used   atomic.Int64 // bytes a second the player reads, over about the last 20 seconds
	mu     sync.Mutex
	items  map[metainfo.Hash]*item
	lan    *lanDoor
	next   *upNext
}

// lanDoor lets one other device on the home network read one file while it plays there.
type lanDoor struct {
	ln    net.Listener
	token string
	path  string
}

type item struct {
	t                *torrent.Torrent
	mu               sync.Mutex
	lastRead, lastUp int64
	lastAt           time.Time
	downRate, upRate float64
	playFile         int
	playPos          int64
	lastPos          int64 // playPos a second ago
}

var fallbackTrackers = [][]string{{
	"udp://tracker.opentrackr.org:1337/announce",
	"udp://open.stealth.si:80/announce",
	"udp://exodus.desync.com:6969/announce",
	"udp://tracker.torrent.eu.org:451/announce",
}}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "-shared" {
		sharedMain()
		return
	}
	dir := flag.String("dir", "", "buffer directory")
	bufferMB := flag.Int64("buffer", 1024, "buffer size in MB")
	memory := flag.Bool("memory", false, "keep the buffer in memory")
	conns := flag.Int("conns", 60, "connections per torrent")
	upKB := flag.Int("up", 0, "upload limit in KB/s, 0 for none")
	downKB := flag.Int("down", 0, "download limit in KB/s, 0 for none")
	upload := flag.Bool("upload", true, "share buffered pieces")
	encrypt := flag.Bool("encrypt", false, "require encrypted peers")
	port := flag.Int("port", 0, "peer port, 0 for random")
	verbose := flag.Bool("v", false, "log more")
	flag.Parse()
	yield()

	level := slog.LevelError
	if *verbose {
		level = slog.LevelInfo
	}
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	debug.SetGCPercent(50)
	// The rest of the TV's processor is for the player and the menus.
	runtime.GOMAXPROCS(max(2, runtime.NumCPU()/2))

	if *dir == "" {
		fatal(errors.New("-dir is required"))
	}
	buf := filepath.Join(*dir, "buffer")
	os.RemoveAll(buf)
	if err := os.MkdirAll(buf, 0o700); err != nil {
		fatal(err)
	}

	e := &engine{items: map[metainfo.Hash]*item{}, up: rate.NewLimiter(rate.Inf, 256<<10), down: rate.NewLimiter(rate.Inf, 256<<10)}
	e.store = newRollingStore(buf, *memory, *bufferMB*mb)
	e.store.evicted = e.onEvicted
	e.setRates(*upKB, *downKB)

	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage = e.store
	cfg.Slogger = logger
	cfg.ListenPort = *port
	cfg.EstablishedConnsPerTorrent = *conns
	cfg.HalfOpenConnsPerTorrent = max(*conns/2, 20)
	cfg.TotalHalfOpenConns = max(*conns, 50)
	cfg.NoUpload = !*upload
	cfg.UploadRateLimiter = e.up
	cfg.DownloadRateLimiter = e.down
	cfg.DisableWebtorrent = true
	// Encrypting is a fifth of all the engine's work, so peers are first asked without. Those that
	// insist on it still get it, and the setting requires it of everyone.
	cfg.HeaderObfuscationPolicy = torrent.HeaderObfuscationPolicy{Preferred: *encrypt, RequirePreferred: *encrypt}
	client, err := torrent.NewClient(cfg)
	if err != nil {
		// The usual cause is a busy or blocked port; a random one nearly always works.
		cfg.ListenPort = 0
		cfg.DisableIPv6 = true
		if client, err = torrent.NewClient(cfg); err != nil {
			fatal(err)
		}
	}
	e.client = client

	token := newToken()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		fatal(err)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /add", e.add)
	mux.HandleFunc("GET /torrent/{hash}", e.status)
	mux.HandleFunc("DELETE /torrent/{hash}", e.remove)
	mux.HandleFunc("GET /stream/{hash}/{file}", e.stream)
	mux.HandleFunc("GET /peek/{hash}/{file}", e.peek)
	mux.HandleFunc("POST /ahead/{hash}/{file}", e.ahead)
	mux.HandleFunc("POST /config", e.config)
	mux.HandleFunc("POST /lan/{hash}/{file}", e.openLan)
	mux.HandleFunc("DELETE /lan", e.closeLan)
	go http.Serve(ln, http.StripPrefix("/"+token, mux))
	go e.sampleRates()
	fmt.Printf("READY http://%s/%s\n", ln.Addr(), token)

	// The app holds our stdin open. When it goes away, so do we.
	io.Copy(io.Discard, os.Stdin)
	client.Close()
	os.RemoveAll(buf)
}

func newToken() string {
	raw := make([]byte, 16)
	rand.Read(raw)
	return hex.EncodeToString(raw)
}

func (e *engine) shutLan() {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.lan != nil {
		e.lan.ln.Close()
		e.lan = nil
	}
}

// openLan opens a port on the home network that serves this one file and nothing else. The address
// carries its own key, so other devices can't guess it, and opening another closes the last one.
func (e *engine) openLan(w http.ResponseWriter, r *http.Request) {
	if e.fromPath(w, r) == nil {
		return
	}
	hash, file := r.PathValue("hash"), r.PathValue("file")
	if _, err := strconv.Atoi(file); err != nil {
		fail(w, 404, errors.New("no such file"))
		return
	}
	e.shutLan()
	ln, err := net.Listen("tcp4", "0.0.0.0:0")
	if err != nil {
		fail(w, 500, err)
		return
	}
	d := &lanDoor{ln: ln, token: newToken()}
	d.path = "/" + d.token + "/film" + fileExt(e, hash, file)
	e.mu.Lock()
	e.lan = d
	e.mu.Unlock()
	go http.Serve(ln, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Access-Control-Allow-Origin", "*")
		h.Set("Access-Control-Allow-Headers", "Range")
		h.Set("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
		switch {
		case r.URL.Path != d.path:
			http.NotFound(w, r)
		case r.Method == http.MethodOptions:
			w.WriteHeader(204)
		case r.Method == http.MethodGet || r.Method == http.MethodHead:
			r.SetPathValue("hash", hash)
			r.SetPathValue("file", file)
			e.stream(w, r)
		default:
			w.WriteHeader(405)
		}
	}))
	reply(w, 200, map[string]any{"port": ln.Addr().(*net.TCPAddr).Port, "path": d.path})
}

func (e *engine) closeLan(w http.ResponseWriter, r *http.Request) {
	e.shutLan()
	reply(w, 200, map[string]bool{"ok": true})
}

// fileExt gives the file's ending, which some players go by.
func fileExt(e *engine, hash, file string) string {
	var ih metainfo.Hash
	n, err := strconv.Atoi(file)
	if ih.FromHexString(hash) != nil || err != nil {
		return ""
	}
	it := e.find(ih)
	if it == nil || it.t.Info() == nil || n < 0 || n >= len(it.t.Files()) {
		return ""
	}
	ext := strings.ToLower(path.Ext(it.t.Files()[n].Path()))
	if _, known := videoTypes[ext]; known {
		return ext
	}
	return ""
}

// videoTypes is spelled out because a TV has no table of its own to look these up in.
var videoTypes = map[string]string{
	".mp4": "video/mp4", ".m4v": "video/mp4", ".mov": "video/quicktime", ".mkv": "video/x-matroska", ".webm": "video/webm",
	".avi": "video/x-msvideo", ".ts": "video/mp2t", ".m2ts": "video/mp2t", ".mpg": "video/mpeg", ".mpeg": "video/mpeg", ".wmv": "video/x-ms-wmv",
	".flv": "video/x-flv", ".ogv": "video/ogg", ".3gp": "video/3gpp",
}

func fatal(err error) {
	fmt.Println("FAILED", err)
	os.Exit(1)
}

// calm is the least it slows down to, in KB/s, once plenty of the film is ready. Loading flat out then
// gains nothing, and keeps the TV's storage and processor from the player and its menus.
const calm = 2 << 10

// brisk is the most it ever loads, in KB/s. It's twice what the heaviest 4K film needs.
const brisk = 24 << 10

// plenty is how much of a film has to be ready before others may load.
func (e *engine) plenty() int64 { return min(max(e.store.limit.Load()/4, 64*mb), 128*mb) }

// pace slows the download while a good part of the buffer is ready, and frees it when that shrinks.
func (e *engine) pace(ahead int64) {
	most := brisk
	if ahead > e.plenty() {
		most = min(max(calm, int(e.used.Load()*2>>10)), brisk)
	}
	kb := int(e.downKB.Load())
	if kb <= 0 || kb > most {
		kb = most
	}
	setRate(e.down, kb)
}

func setRate(l *rate.Limiter, kb int) {
	want := rate.Inf
	if kb > 0 {
		want = rate.Limit(kb << 10)
	}
	if l.Limit() != want {
		l.SetLimit(want)
	}
}

func (e *engine) setRates(upKB, downKB int) {
	e.downKB.Store(int64(downKB))
	setRate(e.up, upKB)
	e.pace(0)
}

func (e *engine) onEvicted(ih metainfo.Hash, piece int) {
	if it := e.find(ih); it != nil && it.t.Info() != nil {
		select {
		case <-it.t.Closed():
		default:
			it.t.Piece(piece).UpdateCompletion()
		}
	}
}

func (e *engine) find(ih metainfo.Hash) *item {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.items[ih]
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, err error) {
	reply(w, code, map[string]string{"error": err.Error()})
}

type addRequest struct {
	Magnet   string   `json:"magnet"`
	InfoHash string   `json:"infoHash"`
	Trackers []string `json:"trackers"`
	Torrent  []byte   `json:"torrent"` // base64 .torrent file
}

func (e *engine) add(w http.ResponseWriter, r *http.Request) {
	var q addRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 32*mb)).Decode(&q); err != nil {
		fail(w, 400, err)
		return
	}
	var spec *torrent.TorrentSpec
	var err error
	switch {
	case len(q.Torrent) > 0:
		var mi *metainfo.MetaInfo
		if mi, err = metainfo.Load(strings.NewReader(string(q.Torrent))); err == nil {
			spec, err = torrent.TorrentSpecFromMetaInfoErr(mi)
		}
	case q.Magnet != "":
		spec, err = torrent.TorrentSpecFromMagnetUri(q.Magnet)
	case len(q.InfoHash) == 40:
		spec, err = torrent.TorrentSpecFromMagnetUri("magnet:?xt=urn:btih:" + q.InfoHash)
	default:
		err = errors.New("nothing to add")
	}
	if err != nil {
		fail(w, 400, fmt.Errorf("that isn't a valid torrent: %w", err))
		return
	}
	for _, tr := range q.Trackers {
		spec.Trackers = append(spec.Trackers, []string{tr})
	}
	if len(q.Torrent) == 0 && len(spec.Trackers) == 0 {
		spec.Trackers = fallbackTrackers
	}
	t, _, err := e.client.AddTorrentSpec(spec)
	if err != nil {
		fail(w, 500, err)
		return
	}
	ih := t.InfoHash()
	e.mu.Lock()
	if old := e.items[ih]; old == nil || old.t != t {
		e.items[ih] = &item{t: t, playFile: -1, lastAt: time.Now()}
	}
	e.mu.Unlock()
	reply(w, 200, map[string]string{"hash": ih.HexString()})
}

func (e *engine) fromPath(w http.ResponseWriter, r *http.Request) *item {
	var ih metainfo.Hash
	if ih.FromHexString(r.PathValue("hash")) == nil {
		if it := e.find(ih); it != nil {
			return it
		}
	}
	fail(w, 404, errors.New("torrent isn't loaded"))
	return nil
}

type fileInfo struct {
	Index int    `json:"index"`
	Path  string `json:"path"`
	Size  int64  `json:"size"`
}

type statusReply struct {
	Hash       string     `json:"hash"`
	Name       string     `json:"name"`
	Ready      bool       `json:"ready"`
	Files      []fileInfo `json:"files"`
	Peers      int        `json:"peers"`
	KnownPeers int        `json:"knownPeers"`
	Seeders    int        `json:"seeders"`
	Down       float64    `json:"down"`
	Up         float64    `json:"up"`
	Downloaded int64      `json:"downloaded"`
	Uploaded   int64      `json:"uploaded"`
	PlayFile   int        `json:"playFile"`
	AheadBytes int64      `json:"aheadBytes"`
	Buffer     int64      `json:"buffer"`
	Limit      int64      `json:"limit"`
	// Held lists the parts of the playing file in the buffer, as fractions of its length.
	Held [][2]float64 `json:"held"`
}

func (e *engine) status(w http.ResponseWriter, r *http.Request) {
	it := e.fromPath(w, r)
	if it == nil {
		return
	}
	st := it.t.Stats()
	it.mu.Lock()
	s := statusReply{
		Hash: it.t.InfoHash().HexString(), Name: it.t.Name(), Ready: it.t.Info() != nil,
		Peers: st.ActivePeers, KnownPeers: st.TotalPeers, Seeders: st.ConnectedSeeders,
		Down: it.downRate, Up: it.upRate,
		Downloaded: st.BytesReadUsefulData.Int64(), Uploaded: st.BytesWrittenData.Int64(),
		PlayFile: it.playFile, Files: []fileInfo{}, Held: [][2]float64{}, Limit: e.store.limit.Load(),
	}
	pos := it.playPos
	it.mu.Unlock()
	e.store.mu.Lock()
	s.Buffer = e.store.used
	e.store.mu.Unlock()
	if s.Ready {
		for i, f := range it.t.Files() {
			s.Files = append(s.Files, fileInfo{i, f.Path(), f.Length()})
		}
		if s.PlayFile >= 0 {
			s.Held, s.AheadBytes = e.held(it, it.t.Files()[s.PlayFile], pos)
		}
	}
	reply(w, 200, s)
}

func (e *engine) held(it *item, f *torrent.File, pos int64) (runs [][2]float64, ahead int64) {
	runs = [][2]float64{}
	st := e.store.torrent(it.t.InfoHash())
	if st == nil || f.Length() == 0 {
		return
	}
	pl := it.t.Info().PieceLength
	begin, end := f.Offset(), f.Offset()+f.Length()
	first, last := int(begin/pl), int((end-1)/pl)
	e.store.mu.Lock()
	have := make([]bool, last-first+1)
	for i := range have {
		p := st.pieces[first+i]
		have[i] = p != nil && p.complete
	}
	e.store.mu.Unlock()
	at := begin + pos
	for i := 0; i < len(have); i++ {
		if !have[i] {
			continue
		}
		j := i
		for j+1 < len(have) && have[j+1] {
			j++
		}
		from, to := max(int64(first+i)*pl, begin), min(int64(first+j+1)*pl, end)
		runs = append(runs, [2]float64{float64(from-begin) / float64(f.Length()), float64(to-begin) / float64(f.Length())})
		if at >= from && at < to {
			ahead = to - at
		}
		i = j
	}
	return
}

func (e *engine) remove(w http.ResponseWriter, r *http.Request) {
	it := e.fromPath(w, r)
	if it == nil {
		return
	}
	e.mu.Lock()
	delete(e.items, it.t.InfoHash())
	n := e.next
	e.mu.Unlock()
	if n != nil && n.it == it {
		e.dropAhead(n)
	}
	it.t.Drop()
	reply(w, 200, map[string]bool{"ok": true})
}

func (e *engine) config(w http.ResponseWriter, r *http.Request) {
	var q struct{ BufferMB, UpKB, DownKB *int }
	if err := json.NewDecoder(r.Body).Decode(&q); err != nil {
		fail(w, 400, err)
		return
	}
	if q.BufferMB != nil && *q.BufferMB >= 32 {
		e.store.setLimit(int64(*q.BufferMB) * mb)
	}
	if q.UpKB != nil && q.DownKB != nil {
		e.setRates(*q.UpKB, *q.DownKB)
	}
	reply(w, 200, map[string]bool{"ok": true})
}

func (e *engine) sampleRates() {
	for range time.Tick(time.Second) {
		e.mu.Lock()
		all := make([]*item, 0, len(e.items))
		for _, it := range e.items {
			all = append(all, it)
		}
		e.mu.Unlock()
		var ahead, used int64
		for _, it := range all {
			it.mu.Lock()
			file, pos := it.playFile, it.playPos
			// A jump isn't watching, and no film needs this much in a second.
			if d := pos - it.lastPos; d > 0 && d < 64*mb {
				used += d
			}
			it.lastPos = pos
			it.mu.Unlock()
			if file >= 0 && it.t.Info() != nil {
				_, a := e.held(it, it.t.Files()[file], pos)
				ahead = max(ahead, a)
			}
		}
		e.used.Store((e.used.Load()*19 + used) / 20)
		e.pace(ahead)
		for _, it := range all {
			st := it.t.Stats()
			d, u, now := st.BytesReadData.Int64(), st.BytesWrittenData.Int64(), time.Now()
			it.mu.Lock()
			if dt := now.Sub(it.lastAt).Seconds(); dt > 0 {
				it.downRate = it.downRate*0.6 + 0.4*float64(d-it.lastRead)/dt
				it.upRate = it.upRate*0.6 + 0.4*float64(u-it.lastUp)/dt
			}
			it.lastRead, it.lastUp, it.lastAt = d, u, now
			it.mu.Unlock()
		}
	}
}

// follower moves the protected window along with the player's read position.
type follower struct {
	torrent.Reader
	it     *item
	st     *storedTorrent
	win    *window
	base   int64 // file offset in the torrent
	length int64
	pl     int64
	limit  func() int64
	pos    int64
	run    int64 // bytes read since the last jump
	index  int
	space  []byte
	ready  []byte // read from the torrent, not yet asked for
}

// reach says how far ahead of a connection to load. A connection that has only just started or
// jumped gets a little, and more the longer it reads on. Kodi and its subtitle add-ons open the
// film several times over, and only the connection that's playing may fill the buffer.
func reach(limit, pl, run int64) int64 {
	if run == 0 {
		// Someone's waiting for this very spot, so nothing else may slow down its piece.
		return 4 * mb
	}
	return min(limit*70/100, max(16*mb, 2*pl)+run*8)
}

func (f *follower) moved() {
	limit := f.limit()
	at := f.base + f.pos
	from := max(at-min(limit*15/100, f.run), f.base)
	to := min(at+reach(limit, f.pl, f.run), f.base+f.length-1)
	f.st.setWindow(f.win, int(from/f.pl), int(at/f.pl), int(to/f.pl))
	f.it.mu.Lock()
	if f.run > 256<<10 || f.it.playFile != f.index {
		f.it.playPos, f.it.playFile = f.pos, f.index
	}
	f.it.mu.Unlock()
}

// Read takes a good helping from the torrent at a time, because each one makes it work out again
// what to load next.
func (f *follower) Read(b []byte) (int, error) {
	if len(f.ready) == 0 {
		if f.space == nil {
			f.space = make([]byte, 512<<10)
		}
		n, err := f.Reader.Read(f.space)
		if n == 0 {
			return 0, err
		}
		f.ready = f.space[:n]
		f.moved()
	}
	n := copy(b, f.ready)
	f.ready = f.ready[n:]
	f.pos += int64(n)
	f.run += int64(n)
	return n, nil
}

func (f *follower) Seek(off int64, whence int) (int64, error) {
	if whence == io.SeekCurrent {
		off, whence = f.pos+off, io.SeekStart
	}
	n, err := f.Reader.Seek(off, whence)
	if err == nil {
		f.ready = nil
		if n != f.pos {
			f.run = 0
		}
		f.pos = n
	}
	return n, err
}

func (e *engine) stream(w http.ResponseWriter, r *http.Request) {
	it := e.fromPath(w, r)
	if it == nil {
		return
	}
	select {
	case <-it.t.GotInfo():
	case <-it.t.Closed():
		fail(w, 410, errors.New("torrent was closed"))
		return
	case <-r.Context().Done():
		return
	}
	index, err := strconv.Atoi(r.PathValue("file"))
	files := it.t.Files()
	if err != nil || index < 0 || index >= len(files) {
		fail(w, 404, errors.New("no such file"))
		return
	}
	file := files[index]
	st := e.store.torrent(it.t.InfoHash())
	if st == nil {
		fail(w, 410, errors.New("torrent was closed"))
		return
	}
	pl := it.t.Info().PieceLength
	e.taken(it, index)
	big := file.Length() > 32*mb
	if big {
		e.pinEnds(it, st, file, pl)
	}

	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	reader := file.NewReader()
	defer reader.Close()
	reader.SetContext(ctx)
	// Not SetResponsive: that hands out data before its piece has passed the hash check, and one
	// bad peer is then enough to break the TV's decoder.
	reader.SetReadaheadFunc(func(c torrent.ReadaheadContext) int64 {
		return reach(e.store.limit.Load(), pl, c.CurrentPos-c.ContiguousReadStartPos)
	})

	ext := strings.ToLower(path.Ext(file.Path()))
	ctype := videoTypes[ext]
	if ctype == "" {
		ctype = mime.TypeByExtension(ext)
	}
	if ctype == "" {
		ctype = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ctype)
	var body io.ReadSeeker = reader
	if big {
		f := &follower{Reader: reader, it: it, st: st, win: &window{}, base: file.Offset(), length: file.Length(), pl: pl, limit: e.store.limit.Load, index: index}
		defer st.dropWindow(f.win)
		body = f
	}
	http.ServeContent(w, r, "", time.Time{}, body)
}

// peek hands out bytes that are already in the buffer and nothing else. It never asks peers for
// anything and never moves the window, so preview pictures can't get in the way of the film.
func (e *engine) peek(w http.ResponseWriter, r *http.Request) {
	it := e.fromPath(w, r)
	if it == nil {
		return
	}
	st := e.store.torrent(it.t.InfoHash())
	if it.t.Info() == nil || st == nil {
		fail(w, 409, errors.New("torrent isn't ready"))
		return
	}
	index, err := strconv.Atoi(r.PathValue("file"))
	files := it.t.Files()
	at, err2 := strconv.ParseInt(r.URL.Query().Get("at"), 10, 64)
	n, err3 := strconv.ParseInt(r.URL.Query().Get("n"), 10, 64)
	if err != nil || err2 != nil || err3 != nil || index < 0 || index >= len(files) || at < 0 || n < 1 {
		fail(w, 400, errors.New("bad request"))
		return
	}
	f := files[index]
	b := make([]byte, max(0, min(n, 2*mb, f.Length()-at)))
	pl := it.t.Info().PieceLength
	got := 0
	for got < len(b) {
		off := f.Offset() + at + int64(got)
		k := st.readHeld(int(off/pl), b[got:], off%pl)
		if k == 0 {
			break
		}
		got += k
	}
	if got == 0 {
		fail(w, 404, errGone)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.Itoa(got))
	w.Write(b[:got])
}

// pinEnds keeps the start and end of the file, where players look for the index, in the buffer.
func (e *engine) pinEnds(it *item, st *storedTorrent, f *torrent.File, pl int64) {
	begin, end := f.Offset(), f.Offset()+f.Length()
	pins := []int{int(begin / pl)}
	for i := int((end - 2*mb) / pl); i <= int((end-1)/pl); i++ {
		pins = append(pins, i)
	}
	st.pin(pins...)
	for _, p := range pins {
		it.t.Piece(p).SetPriority(torrent.PiecePriorityHigh)
	}
}
