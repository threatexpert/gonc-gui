package mobilegonc

// FlowRelayListener receives one terminal device error from the session that registered it.
type FlowRelayListener interface {
	LinkFailed(reason string)
}
