// Run from an empty output directory. All inputs are relative to this module.
import { createHash } from 'node:crypto'
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { extname } from 'node:path'

if (readdirSync('.').length) throw new Error('Use an empty output directory')
const read = name => readFileSync(new URL('./web/' + name, import.meta.url))
for (const name of ['credit.js', 'credit.css', 'external-keys.js', 'external-keys.css',
                    'start.html', 'start.js', 'start.css']) {
  const data = name.startsWith('external-keys.')
    ? Buffer.concat([read(name), Buffer.from('\n'), read('referral' + extname(name))])
    : read(name)
  writeFileSync(name, data, { flag: 'wx' })
  console.log(createHash('sha256').update(data).digest('hex') + '  ' + name)
}
