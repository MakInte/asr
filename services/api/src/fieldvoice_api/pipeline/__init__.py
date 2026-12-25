"""The speech pipeline (plan phase 2): transcribe (`stt` queue), extract and verify (`extract` queue).

Everything runs on the appliance: the speech model and the language model load from local paths shipped
in the bundle, and nothing here opens a connection outside the appliance.
"""
