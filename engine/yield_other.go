//go:build !android

package main

import "os"

func yield() {}

func flush(f *os.File) { f.Sync() }
