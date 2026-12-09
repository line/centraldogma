import { fireEvent, waitFor, within } from '@testing-library/react';
import { AllowPublicRepositoriesToggle } from 'dogma/features/project/settings/AllowPublicRepositoriesToggle';
import { renderWithProviders } from 'dogma/util/test-utils';

const mockUpdate = jest.fn(() => ({ unwrap: async () => ({}) }));

jest.mock('dogma/features/api/apiSlice', () => ({
  ...jest.requireActual('dogma/features/api/apiSlice'),
  useUpdateAllowPublicRepositoriesMutation: () => [mockUpdate, { isLoading: false }],
}));

describe('AllowPublicRepositoriesToggle', () => {
  beforeEach(() => {
    mockUpdate.mockClear();
  });

  it.each([
    [false, 'Allow public repositories'],
    [true, 'Disallow public repositories'],
  ])('requires confirmation before changing the project policy from %s', async (allowed, action) => {
    const { getByLabelText, getByRole, queryByRole } = renderWithProviders(
      <AllowPublicRepositoriesToggle projectName="foo" allowed={allowed} canEdit />,
    );
    const policySwitch = getByLabelText('Allow public repositories');

    fireEvent.click(policySwitch);
    expect(mockUpdate).not.toHaveBeenCalled();
    expect(policySwitch).toHaveProperty('checked', allowed);
    const { getByRole: getDialogButton } = within(getByRole('alertdialog', { name: action + '?' }));
    fireEvent.click(getDialogButton('button', { name: 'Cancel' }));
    await waitFor(() => expect(queryByRole('alertdialog')).not.toBeInTheDocument());
    expect(mockUpdate).not.toHaveBeenCalled();

    fireEvent.click(policySwitch);
    fireEvent.click(within(getByRole('alertdialog')).getByRole('button', { name: action }));
    await waitFor(() => expect(mockUpdate).toHaveBeenCalledWith({ projectName: 'foo', allow: !allowed }));
    expect(mockUpdate).toHaveBeenCalledTimes(1);
  });

  it('shows the current policy to users who cannot edit it', () => {
    const { getByLabelText, getByText } = renderWithProviders(
      <AllowPublicRepositoriesToggle projectName="foo" allowed={false} canEdit={false} />,
    );

    expect(getByLabelText('Allow public repositories')).toBeDisabled();
    expect(getByText('A project owner can change this setting.')).toBeVisible();
  });
});
