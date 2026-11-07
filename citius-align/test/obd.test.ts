import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { sessionObdSamples, nativeObdPayload, type ObdSample } from '../src/data/obd.ts';

describe('OBD export timing and native payloads', () => {
  it('uses the fitted phone clock with drift and keeps samples without nearby GPS', () => {
    const samples = sessionObdSamples([
      {source:'obd', elapsed_ns:'2000000000', phone_utc_ms:'999999', obd_pid:'AB', obd_channel:'Custom', obd_unit:'x', obd_value:'0'},
      {source:'obd', elapsed_ns:'1000000000', phone_utc_ms:'999999', obd_pid:'0C', obd_channel:'RPM', obd_unit:'rpm', obd_value:'3500'},
    ], {a:1.002, b:100000});
    assert.deepEqual(samples.map(s => s.timeMs), [101002, 102004]);
    assert.deepEqual(samples.map(s => s.value), [3500, 0]);
  });

  it('emits standard payloads only for known units and reversible single-value PIDs', () => {
    const base: ObdSample = {timeMs:0,pid:'0C',channel:'Engine speed',unit:'rpm',value:3500,latencyMs:null};
    assert.deepEqual(nativeObdPayload(base), {pid:12,rawData:[0x36,0xb0]});
    assert.deepEqual(nativeObdPayload({...base,pid:'05',unit:'C',value:90}), {pid:5,rawData:[130]});
    assert.deepEqual(nativeObdPayload({...base,pid:'42',unit:'V',value:14.2}), {pid:66,rawData:[0x37,0x78]});
    assert.equal(nativeObdPayload({...base,unit:'unknown'}), null);
    assert.equal(nativeObdPayload({...base,value:-100}), null);
    assert.equal(nativeObdPayload({...base,pid:'14'}), null); // multi-value sensor data cannot be reconstructed from one channel
    assert.equal(nativeObdPayload({...base,pid:'AB'}), null); // still preserved in developer fields
  });
});
