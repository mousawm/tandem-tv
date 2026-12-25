package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// rollingStore keeps at most `limit` bytes of torrent data. Pieces are held one per file (or in
// memory) so that a watched piece can be deleted the moment its space is needed.
type rollingStore struct {
	dir      string
	inMemory bool
	limit    atomic.Int64
	capFn    func() (int64, bool)

	flushing sync.Mutex // one flush at a time
	mu       sync.Mutex
	used     int64
	torrents map[metainfo.Hash]*storedTorrent

	// evicted is called, without locks held, after a piece has been dropped.
	evicted func(ih metainfo.Hash, piece int)
}

type storedTorrent struct {
	store   *rollingStore
	hash    metainfo.Hash
	dir     string
	pieces  map[int]*storedPiece
	pinned  map[int]bool
	windows map[*window]struct{}
	closed  bool
}

type storedPiece struct {
	t        *storedTorrent
	index    int
	size     int64
	file     *os.File
	mem      []byte
	complete bool
	lastUse  time.Time
	unsaved  atomic.Int64 // bytes written since the file was last flushed
}

// flushEvery bounds how much waits to be written to storage. Left alone, the system gathers
// hundreds of megabytes and writes them in one go, and any app that saves something meanwhile,
// such as Kodi opening a film, stands still until that's done.
const flushEvery = 4 << 20

// window is the range of pieces one open player connection cares about.
type window struct{ from, at, to int }

func newRollingStore(dir string, inMemory bool, limit int64) *rollingStore {
	s := &rollingStore{dir: dir, inMemory: inMemory, torrents: map[metainfo.Hash]*storedTorrent{}}
	s.limit.Store(limit)
	s.capFn = func() (int64, bool) { return s.limit.Load(), true }
	return s
}

func (s *rollingStore) OpenTorrent(_ context.Context, info *metainfo.Info, ih metainfo.Hash) (storage.TorrentImpl, error) {
	t := &storedTorrent{
		store: s, hash: ih, dir: filepath.Join(s.dir, ih.HexString()),
		pieces: map[int]*storedPiece{}, pinned: map[int]bool{}, windows: map[*window]struct{}{},
	}
	if !s.inMemory {
		if err := os.MkdirAll(t.dir, 0o700); err != nil {
			return storage.TorrentImpl{}, err
		}
	}
	s.mu.Lock()
	s.torrents[ih] = t
	s.mu.Unlock()
	return storage.TorrentImpl{
		Piece:    func(p metainfo.Piece) storage.PieceImpl { return &pieceHandle{t: t, index: p.Index(), size: p.Length()} },
		Close:    t.close,
		Capacity: &s.capFn,
	}, nil
}

func (t *storedTorrent) close() error {
	t.store.mu.Lock()
	defer t.store.mu.Unlock()
	if t.closed {
		return nil
	}
	t.closed = true
	for i := range t.pieces {
		t.dropLocked(i)
	}
	if t.store.torrents[t.hash] == t {
		delete(t.store.torrents, t.hash)
	}
	if !t.store.inMemory {
		return os.RemoveAll(t.dir)
	}
	return nil
}

func (t *storedTorrent) path(i int) string { return filepath.Join(t.dir, fmt.Sprintf("%d.part", i)) }

func (t *storedTorrent) dropLocked(i int) {
	p := t.pieces[i]
	if p == nil {
		return
	}
	delete(t.pieces, i)
	t.store.used -= p.size
	if p.file != nil {
		p.file.Close()
		os.Remove(t.path(i))
	}
	p.mem = nil
}

// distance says how expendable a piece is: 0 means a player needs it, larger means drop it sooner.
// Pieces already watched go before pieces still ahead.
func (t *storedTorrent) distance(i int) int {
	if t.pinned[i] {
		return 0
	}
	if len(t.windows) == 0 {
		return 1
	}
	best := int(^uint(0) >> 1)
	for w := range t.windows {
		d := 0
		switch {
		case i < w.from:
			d = (w.from - i) * 1000
		case i > w.to:
			d = i - w.to
		}
		if d < best {
			best = d
		}
	}
	return best
}

type evictedPiece struct {
	ih    metainfo.Hash
	index int
}

// makeRoomLocked drops pieces until `need` more bytes fit, never touching what a player needs.
func (s *rollingStore) makeRoomLocked(need int64) (gone []evictedPiece) {
	for s.used+need > s.limit.Load() {
		var vt *storedTorrent
		victim, worst := -1, 0
		var oldest time.Time
		for _, t := range s.torrents {
			for i, p := range t.pieces {
				if !p.complete {
					continue
				}
				d := t.distance(i)
				if d > worst || (d == worst && d > 0 && p.lastUse.Before(oldest)) {
					vt, victim, worst, oldest = t, i, d, p.lastUse
				}
			}
		}
		if victim < 0 {
			return
		}
		vt.dropLocked(victim)
		gone = append(gone, evictedPiece{vt.hash, victim})
	}
	return
}

func (s *rollingStore) announce(gone []evictedPiece) {
	if len(gone) == 0 || s.evicted == nil {
		return
	}
	go func() {
		for _, g := range gone {
			s.evicted(g.ih, g.index)
		}
	}()
}

func (s *rollingStore) setLimit(n int64) {
	s.limit.Store(n)
	s.mu.Lock()
	gone := s.makeRoomLocked(0)
	s.mu.Unlock()
	s.announce(gone)
}

func (s *rollingStore) torrent(ih metainfo.Hash) *storedTorrent {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.torrents[ih]
}

func (t *storedTorrent) pin(pieces ...int) {
	t.store.mu.Lock()
	defer t.store.mu.Unlock()
	t.pinned = map[int]bool{}
	for _, p := range pieces {
		t.pinned[p] = true
	}
}

func (t *storedTorrent) setWindow(w *window, from, at, to int) {
	t.store.mu.Lock()
	w.from, w.at, w.to = from, at, to
	t.windows[w] = struct{}{}
	t.store.mu.Unlock()
}

func (t *storedTorrent) dropWindow(w *window) {
	t.store.mu.Lock()
	delete(t.windows, w)
	t.store.mu.Unlock()
}

// pieceHandle is what the torrent client holds; the data behind it may come and go.
type pieceHandle struct {
	t     *storedTorrent
	index int
	size  int64
}

var errGone = errors.New("piece is no longer in the buffer")

func (h *pieceHandle) WriteAt(b []byte, off int64) (int, error) {
	s := h.t.store
	s.mu.Lock()
	if h.t.closed {
		s.mu.Unlock()
		return 0, errGone
	}
	p := h.t.pieces[h.index]
	var gone []evictedPiece
	if p == nil {
		gone = s.makeRoomLocked(h.size)
		p = &storedPiece{t: h.t, index: h.index, size: h.size}
		if s.inMemory {
			p.mem = make([]byte, h.size)
		} else {
			f, err := os.OpenFile(h.t.path(h.index), os.O_RDWR|os.O_CREATE|os.O_TRUNC, 0o600)
			if err != nil {
				s.mu.Unlock()
				s.announce(gone)
				return 0, err
			}
			p.file = f
		}
		h.t.pieces[h.index] = p
		s.used += h.size
	}
	p.lastUse = time.Now()
	file, mem := p.file, p.mem
	s.mu.Unlock()
	s.announce(gone)
	if mem != nil {
		return copy(mem[off:], b), nil
	}
	n, err := file.WriteAt(b, off)
	if p.unsaved.Add(int64(n)) >= flushEvery {
		p.unsaved.Store(0)
		s.flushing.Lock()
		flush(file)
		s.flushing.Unlock()
	}
	return n, err
}

func (h *pieceHandle) ReadAt(b []byte, off int64) (int, error) {
	s := h.t.store
	s.mu.Lock()
	p := h.t.pieces[h.index]
	if p == nil {
		s.mu.Unlock()
		return 0, errGone
	}
	p.lastUse = time.Now()
	file, mem := p.file, p.mem
	s.mu.Unlock()
	if off >= h.size {
		return 0, io.EOF
	}
	short := false
	if int64(len(b)) > h.size-off {
		b, short = b[:h.size-off], true
	}
	var n int
	var err error
	if mem != nil {
		n = copy(b, mem[off:])
	} else {
		n, err = file.ReadAt(b, off)
	}
	if err == nil && short {
		err = io.EOF
	}
	return n, err
}

// readHeld copies from a finished piece without counting as use, or returns 0 when it isn't held.
func (t *storedTorrent) readHeld(index int, b []byte, off int64) int {
	s := t.store
	s.mu.Lock()
	p := t.pieces[index]
	if p == nil || !p.complete || off >= p.size {
		s.mu.Unlock()
		return 0
	}
	file, mem, size := p.file, p.mem, p.size
	s.mu.Unlock()
	if int64(len(b)) > size-off {
		b = b[:size-off]
	}
	if mem != nil {
		return copy(b, mem[off:])
	}
	n, _ := file.ReadAt(b, off)
	return n
}

func (h *pieceHandle) setComplete(v bool) error {
	h.t.store.mu.Lock()
	defer h.t.store.mu.Unlock()
	if p := h.t.pieces[h.index]; p != nil {
		p.complete = v
	} else if v {
		return errGone
	}
	return nil
}

func (h *pieceHandle) MarkComplete() error    { return h.setComplete(true) }
func (h *pieceHandle) MarkNotComplete() error { return h.setComplete(false) }

func (h *pieceHandle) Completion() storage.Completion {
	h.t.store.mu.Lock()
	defer h.t.store.mu.Unlock()
	p := h.t.pieces[h.index]
	return storage.Completion{Ok: true, Complete: p != nil && p.complete}
}
