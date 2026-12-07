// Misbehaving adapter for transport tests: invalid JSON, a foreign-run frame, an stderr flood,
// then exit without a terminal frame (transport lost).
process.stdout.write(JSON.stringify({ type: 'ready', protocol: 1 }) + '\n');
process.stdin.once('data', () => {
  process.stdout.write('this is not json\n');
  process.stdout.write('{"type":"text_delta","runId":"someone-else","text":"leak"}\n');
  process.stdout.write('{"type":"brand_new_frame","runId":"x"}\n');
  for (let i = 0; i < 2000; i++) process.stderr.write('x'.repeat(1000) + '\n');
  setTimeout(() => process.exit(7), 100);
});
