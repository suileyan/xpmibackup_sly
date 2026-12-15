//go:build !linux && !darwin && !windows

package main

import "os"

func clonePart(*os.File, string, int64) *os.File { return nil }
