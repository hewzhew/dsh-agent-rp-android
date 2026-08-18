/** DSH rc.7 Consumer for stable, non-sensitive Native Host discovery facts. */

export const name = 'mobile-native-host-shell-env-rc7'
export const inject = ['nativeHost', 'shellEnv']

/** Register safe Native Host facts in the rc.7 managed shell environment. */
export function apply(ctx) {
  const manifest = ctx.nativeHost.manifest()
  const capabilities = manifest.capabilities
    .map(capability => `${String(capability.id)}@${String(capability.version)}`)
    .sort((left, right) => left.localeCompare(right))
    .join(',')
  ctx.shellEnv.register({
    name: 'native-host',
    variables: {
      DSH_NATIVE_HOST_CAPABILITIES: {
        description: 'Comma-separated native-host capability ids and versions available to this DSH process.',
      },
      DSH_NATIVE_HOST_PLATFORM: {
        description: 'Operating-system family of the native application supervising this DSH process.',
      },
      DSH_NATIVE_HOST_PROTOCOL: {
        description: 'Native-host protocol family and manifest version available to this DSH process.',
      },
    },
    resolve: () => ({
      DSH_NATIVE_HOST_CAPABILITIES: capabilities,
      DSH_NATIVE_HOST_PLATFORM: manifest.host.platform,
      DSH_NATIVE_HOST_PROTOCOL: `${manifest.protocol}/${String(manifest.version)}`,
    }),
  })
}
