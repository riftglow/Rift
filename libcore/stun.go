package libcore

import (
	"fmt"
	"strings"

	"libcore/stun"
)

type StunResult struct {
	Text    string
	Success bool
}

func StunTest(server string) *StunResult {
	//note: this library doesn't support stun1.l.google.com:19302
	ret := &StunResult{}
	var text string

	// Old NAT Type Test
	client := stun.NewClient()
	client.SetServerAddr(server)
	nat, host, discoverErr, fakeFullCone := client.Discover()
	var errText string
	if discoverErr != nil {
		errText += fmt.Sprintln("Discover Error:", discoverErr.Error())
		text += fmt.Sprintln("Discover Error:", discoverErr.Error())
	}

	if fakeFullCone {
		text += fmt.Sprintln("Fake fullcone (no endpoint IP change) detected!!")
	}

	if host != nil {
		text += fmt.Sprintln("NAT Type:", nat)
		text += fmt.Sprintln("External IP Family:", host.Family())
		text += fmt.Sprintln("External IP:", host.IP())
		text += fmt.Sprintln("External Port:", host.Port())
	}

	// New NAT Test

	natBehavior, behaviorErr := client.BehaviorTest()
	if behaviorErr != nil {
		errText += fmt.Sprintln("BehaviorTest Error:", behaviorErr.Error())
		text += fmt.Sprintln("BehaviorTest Error:", behaviorErr.Error())
	}

	if natBehavior != nil {
		text += fmt.Sprintln("Mapping Behavior:", natBehavior.MappingType)
		text += fmt.Sprintln("Filtering Behavior:", natBehavior.FilteringType)
		text += fmt.Sprintln("Normal NAT Type:", natBehavior.NormalType())
	}

	// Both probes must succeed: a failed probe used to be reported as
	// success (ret.Success was unconditionally true) and its error text
	// shown as a result. On failure text carries only the error summary
	// so the caller can surface it as the failure reason.
	if discoverErr == nil && behaviorErr == nil {
		ret.Success = true
		ret.Text = strings.TrimRight(text, "\n")
	} else {
		ret.Success = false
		ret.Text = strings.TrimRight(errText, "\n")
	}
	return ret
}
