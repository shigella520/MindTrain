// Regenerates the Trainer Core API types into a temp file and fails if the committed file differs.
import { execFileSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const webRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const contract = resolve(webRoot, '../../contracts/openapi/trainer-core.yaml')
const committed = resolve(webRoot, 'src/types/generated/trainer-core.ts')
const tempDir = mkdtempSync(join(tmpdir(), 'mindtrain-api-types-'))
const generated = join(tempDir, 'trainer-core.ts')

try {
  const cli = resolve(webRoot, 'node_modules/openapi-typescript/bin/cli.js')
  execFileSync(process.execPath, [cli, contract, '-o', generated], { cwd: webRoot, stdio: ['ignore', 'ignore', 'inherit'] })
  if (readFileSync(generated, 'utf8') !== readFileSync(committed, 'utf8')) {
    console.error('src/types/generated/trainer-core.ts is out of date with contracts/openapi/trainer-core.yaml.')
    console.error('Run `pnpm gen:api` in apps/web and commit the result.')
    process.exitCode = 1
  } else {
    console.log('Generated API types are up to date.')
  }
} finally {
  rmSync(tempDir, { recursive: true, force: true })
}
