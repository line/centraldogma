import type { SidebarsConfig } from '@docusaurus/plugin-content-docs';

const sidebars: SidebarsConfig = {
  docsSidebar: [
    'index',
    'quickstart',
    {
      type: 'category',
      label: 'Concepts',
      link: { type: 'doc', id: 'concepts' },
      items: [
        'concepts/repositories-and-revisions',
        'concepts/watch',
        'concepts/replication',
      ],
    },
    {
      type: 'category',
      label: 'Server Configuration',
      link: {
        type: 'generated-index',
        slug: '/category/setting-up',
        description: 'Install and configure Central Dogma servers.',
      },
      items: [
        'setup-installation',
        'setup-configuration',
        'auth',
        'encryption-at-rest',
        'known-issues',
      ],
    },
    {
      type: 'category',
      label: 'Web UI',
      link: { type: 'doc', id: 'web-ui' },
      items: [
        'web-ui/access-control',
        'mirroring',
        'templates-variables',
        'xds',
      ],
    },
    {
      type: 'category',
      label: 'Java client library',
      link: { type: 'doc', id: 'client-java' },
      items: [
        'client-java/connecting',
        'client-java/reading',
        'client-java/watching',
        'client-java/writing',
        'client-java/spring-boot',
      ],
    },
    'client-cli',
    'client-java/spring-cloud-config',
  ],
};

export default sidebars;
