package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strconv"
	"time"

	"github.com/anacrolix/torrent"
)

// upNext is the beginning of the next episode, loaded while the current one still plays.
type upNext struct {
	it     *item
	index  int
	cancel context.CancelFunc
	st     *storedTorrent
	wins   []*window
}

// aheadSize is how much of the next episode to have ready: enough for a minute or more of most films,
// and a small enough part of the buffer that the film that's playing never misses it.
func aheadSize(limit int64) int64 { return min(max(limit*12/100, 8*mb), 128*mb) }

// atEase says whether everything that's playing has plenty ready, or all there is of it.
func (e *engine) atEase() bool {
	e.mu.Lock()
	all := make([]*item, 0, len(e.items))
	for _, it := range e.items {
		all = append(all, it)
	}
	e.mu.Unlock()
	for _, it := range all {
		it.mu.Lock()
		file, pos := it.playFile, it.playPos
		it.mu.Unlock()
		if file < 0 || it.t.Info() == nil {
			continue
		}
		f := it.t.Files()[file]
		if _, a := e.held(it, f, pos); a <= e.plenty() && pos+a < f.Length() {
			return false
		}
	}
	return true
}

// dropAhead forgets the next episode, or only `which` when that's given and still the one.
func (e *engine) dropAhead(which *upNext) {
	e.mu.Lock()
	n := e.next
	if n == nil || which != nil && n != which {
		e.mu.Unlock()
		return
	}
	e.next = nil
	e.mu.Unlock()
	n.cancel()
	for _, w := range n.wins {
		n.st.dropWindow(w)
	}
}

// taken lets go of the next episode a while after it has started to play. By then the player's own
// window holds what it needs.
func (e *engine) taken(it *item, index int) {
	e.mu.Lock()
	n := e.next
	e.mu.Unlock()
	if n != nil && n.it == it && n.index == index {
		n.cancel()
		time.AfterFunc(30*time.Second, func() { e.dropAhead(n) })
	}
}

// ahead starts loading the beginning of a file that will be played soon. The film that plays now
// comes first: this only takes its turn while that one has plenty.
func (e *engine) ahead(w http.ResponseWriter, r *http.Request) {
	it := e.fromPath(w, r)
	if it == nil {
		return
	}
	index, err := strconv.Atoi(r.PathValue("file"))
	st := e.store.torrent(it.t.InfoHash())
	if it.t.Info() == nil || st == nil || err != nil || index < 0 || index >= len(it.t.Files()) {
		fail(w, 409, errors.New("torrent isn't ready"))
		return
	}
	e.dropAhead(nil)
	f := it.t.Files()[index]
	pl := it.t.Info().PieceLength
	size := min(aheadSize(e.store.limit.Load()), f.Length())
	begin, end := f.Offset(), f.Offset()+f.Length()
	ctx, cancel := context.WithCancel(context.Background())
	n := &upNext{it: it, index: index, cancel: cancel, st: st, wins: []*window{{}, {}}}
	st.setWindow(n.wins[0], int(begin/pl), int(begin/pl), int((begin+size-1)/pl))
	// Players look for the index at the end of the file.
	tail := min(2*mb, f.Length())
	st.setWindow(n.wins[1], int((end-tail)/pl), int((end-tail)/pl), int((end-1)/pl))
	e.mu.Lock()
	e.next = n
	e.mu.Unlock()
	go func() {
		if e.loadPart(ctx, f, 0, min(size, 4*mb)) && e.loadPart(ctx, f, f.Length()-tail, tail) {
			e.loadPart(ctx, f, min(size, 4*mb), size-min(size, 4*mb))
		}
	}()
	reply(w, 200, map[string]int64{"size": size})
}

// loadPart reads a stretch of a file into the buffer, a little at a time.
func (e *engine) loadPart(ctx context.Context, f *torrent.File, from, n int64) bool {
	if n <= 0 {
		return true
	}
	r := f.NewReader()
	defer r.Close()
	r.SetContext(ctx)
	r.SetReadahead(4 * mb)
	if _, err := r.Seek(from, io.SeekStart); err != nil {
		return false
	}
	b := make([]byte, 256<<10)
	for n > 0 {
		for !e.atEase() {
			r.SetReadahead(0)
			select {
			case <-ctx.Done():
				return false
			case <-time.After(time.Second):
			}
		}
		r.SetReadahead(4 * mb)
		k, err := r.Read(b[:min(n, int64(len(b)))])
		n -= int64(k)
		if err != nil {
			return errors.Is(err, io.EOF)
		}
	}
	return true
}
