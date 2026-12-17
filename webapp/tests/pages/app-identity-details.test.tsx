import { fireEvent, waitFor, within } from '@testing-library/react';
import type { UserAndTimestamp } from 'dogma/common/UserAndTimestamp';
import AppIdentityDetailsPage from '../../src/pages/app/settings/app-identities/[appId]';
import { renderWithProviders } from 'dogma/util/test-utils';

const mockUpdate = jest.fn(() => ({ unwrap: async () => ({}) }));
let mockDeactivation: UserAndTimestamp | undefined;

jest.mock('next/router', () => ({
  useRouter: () => ({
    query: { appId: 'sample-app' },
    asPath: '/app/settings/app-identities/sample-app',
  }),
}));

jest.mock('dogma/features/api/apiSlice', () => ({
  ...jest.requireActual('dogma/features/api/apiSlice'),
  useGetAppIdentityDetailsQuery: () => ({
    currentData: {
      identity: {
        appId: 'sample-app',
        type: 'TOKEN',
        systemAdmin: false,
        allowGuestAccess: false,
        creation: { user: 'creator@localhost.localdomain', timestamp: '2026-01-01T00:00:00Z' },
        deactivation: mockDeactivation,
      },
      projects: { 'sample-project': 'MEMBER' },
      repositories: { 'repo-only-project': { 'private-config': 'READ' } },
    },
    isLoading: false,
  }),
  useUpdateAppIdentityGuestAccessMutation: () => [mockUpdate, { isLoading: false }],
}));

const creator = {
  login: 'creator',
  name: 'Creator',
  email: 'creator@localhost.localdomain',
  roles: [],
  systemAdmin: false,
};

beforeEach(() => {
  mockDeactivation = undefined;
});

it('shows registered projects and changes scope only when the creator saves it', async () => {
  mockUpdate.mockClear();
  const { getByRole, getByText } = renderWithProviders(<AppIdentityDetailsPage />, {
    preloadedState: { auth: { user: creator, csrfToken: null, isInAnonymousMode: false, isLoading: false } },
  });
  expect(getByText('Created by creator@localhost.localdomain')).toBeVisible();
  expect(getByRole('heading', { name: 'Project roles' })).toBeVisible();
  expect(getByRole('heading', { name: 'Repository roles' })).toBeVisible();
  expect(getByRole('columnheader', { name: 'Direct role' })).toBeVisible();
  expect(getByRole('button', { name: 'Deactivate' })).toBeVisible();
  expect(getByRole('link', { name: 'sample-project' })).toHaveAttribute('href', '/app/projects/sample-project');
  expect(within(getByRole('row', { name: /sample-project/ })).getByText('MEMBER')).toBeVisible();
  expect(getByRole('link', { name: 'private-config' })).toHaveAttribute(
    'href',
    '/app/projects/repo-only-project/repos/private-config/tree/head',
  );
  expect(within(getByRole('row', { name: /private-config/ })).getByText('READ')).toBeVisible();

  fireEvent.click(getByRole('button', { name: 'Edit scope' }));
  const dialog = within(getByRole('dialog', { name: 'Edit access scope' }));
  const save = dialog.getByRole('button', { name: 'Save changes' });
  expect(save).toBeDisabled();
  fireEvent.click(dialog.getByRole('radio', { name: /Guest access/ }));
  expect(mockUpdate).not.toHaveBeenCalled();
  fireEvent.click(save);
  await waitFor(() => expect(mockUpdate).toHaveBeenCalledWith({ appId: 'sample-app', allowGuestAccess: true }));
});

it('omits scope editing for a user who does not manage the app identity', () => {
  const { queryByRole } = renderWithProviders(<AppIdentityDetailsPage />, {
    preloadedState: {
      auth: {
        user: { ...creator, email: 'other@localhost.localdomain' },
        csrfToken: null,
        isInAnonymousMode: false,
        isLoading: false,
      },
    },
  });
  expect(queryByRole('button', { name: 'Edit scope' })).not.toBeInTheDocument();
  expect(queryByRole('button', { name: 'Deactivate' })).not.toBeInTheDocument();
});

it('offers activation to the creator of an inactive identity', () => {
  mockDeactivation = { user: creator.email, timestamp: '2026-01-02T00:00:00Z' };
  const { getByRole, queryByRole } = renderWithProviders(<AppIdentityDetailsPage />, {
    preloadedState: { auth: { user: creator, csrfToken: null, isInAnonymousMode: false, isLoading: false } },
  });

  expect(getByRole('button', { name: 'Activate' })).toBeVisible();
  expect(queryByRole('button', { name: 'Deactivate' })).not.toBeInTheDocument();
});
