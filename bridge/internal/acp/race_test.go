//go:build race

package acp

// raceDetector marks a -race build: the timing budgets in these tests measure
// wall-clock read costs, which the race detector inflates several times over.
const raceDetector = true
