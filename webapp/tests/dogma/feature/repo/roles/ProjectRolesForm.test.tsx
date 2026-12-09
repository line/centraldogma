import { renderWithProviders } from 'dogma/util/test-utils';
import { ProjectRolesForm } from 'dogma/features/repo/roles/ProjectRolesForm';

describe('ProjectRolesForm', () => {
  it('shows visibility choices before member roles for a private repository', () => {
    const { getAllByText, getByRole, getAllByRole } = renderWithProviders(
      <ProjectRolesForm
        projectName="foo"
        repoName="bar"
        projectRoles={{ member: 'WRITE', guest: null }}
        allowPublicRepositories={true}
      />,
    );
    const [visibility, member] = getAllByRole('group');
    expect(visibility).toHaveTextContent('Visibility');
    expect(member).toHaveTextContent('Member');
    // Shown as both the current-state badge and the radio label.
    expect(getAllByText('Private').length).toBeGreaterThan(1);
    const publicRadio = getByRole('radio', { name: /Public/ });
    expect(publicRadio).not.toBeChecked();
    expect(publicRadio).toBeEnabled();
  });

  it('marks a guest READ repository as Public', () => {
    const { getByRole } = renderWithProviders(
      <ProjectRolesForm
        projectName="foo"
        repoName="bar"
        projectRoles={{ member: 'WRITE', guest: 'READ' }}
        allowPublicRepositories={true}
      />,
    );
    expect(getByRole('radio', { name: /Public/ })).toBeChecked();
  });

  it('shows why the Public option is disabled when the project disallows it', () => {
    const { getByRole, getByText } = renderWithProviders(
      <ProjectRolesForm
        projectName="foo"
        repoName="bar"
        projectRoles={{ member: 'WRITE', guest: null }}
        allowPublicRepositories={false}
      />,
    );
    const publicRadio = getByRole('radio', { name: /^Public / });
    expect(publicRadio).toBeDisabled();
    expect(getByText('Anyone who signs in can read this repository.')).toBeVisible();
    expect(getByText('Apps with guest access can read it too.')).toBeVisible();
    expect(getByText("This project doesn't allow public repositories.")).toBeVisible();
    expect(publicRadio).toHaveAccessibleDescription(/This project doesn't allow public repositories\./);
    const settingsLink = getByRole('link', { name: 'Project Settings' });
    expect(settingsLink).toBeVisible();
    expect(settingsLink).toHaveAttribute('href', '/app/projects/foo/settings/roles');
  });

  it('keeps the Public option enabled for a legacy public repository in a disallowing project', () => {
    // The owner must still be able to switch such a repository to private.
    const { getByRole } = renderWithProviders(
      <ProjectRolesForm
        projectName="foo"
        repoName="bar"
        projectRoles={{ member: 'WRITE', guest: 'READ' }}
        allowPublicRepositories={false}
      />,
    );
    const publicRadio = getByRole('radio', { name: /Public/ });
    expect(publicRadio).toBeChecked();
    expect(publicRadio).toBeEnabled();
    expect(getByRole('radio', { name: /Private/ })).toBeEnabled();
  });
});
