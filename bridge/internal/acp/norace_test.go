//go:build !race

package acp

// raceDetector is false for a normal build, so the timing budgets in these
// tests are enforced exactly as written.
const raceDetector = false
