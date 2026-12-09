import {
  Badge,
  Box,
  Flex,
  FormControl,
  FormLabel,
  Link,
  Radio,
  RadioGroup,
  Spacer,
  Stack,
  Text,
  useColorModeValue,
  VStack,
} from '@chakra-ui/react';
import { RepositoryRole } from 'dogma/features/auth/RepositoryRole';
import {
  ConfirmUpdateRepositoryProjectRoles,
  VisibilityChange,
} from 'dogma/features/repo/roles/ConfirmUpdateRepositoryProjectRoles';
import { ProjectRolesDto } from 'dogma/features/repo/RepositoriesMetadataDto';
import NextLink from 'next/link';
import { useId } from 'react';
import { Controller, useForm } from 'react-hook-form';

const getRole = (role: RepositoryRole | null) => {
  return role || 'NONE';
};

export const ProjectRolesForm = ({
  projectName,
  repoName,
  projectRoles,
  allowPublicRepositories,
}: {
  projectName: string;
  repoName: string;
  projectRoles: ProjectRolesDto;
  allowPublicRepositories: boolean;
}) => {
  const {
    handleSubmit,
    control,
    reset,
    watch,
    formState: { isDirty },
  } = useForm<ProjectRolesDto>({
    values: projectRoles,
    resetOptions: { keepDirtyValues: true },
  });
  const descriptionColor = useColorModeValue('gray.600', 'gray.300');
  const publicRadioId = useId();
  const publicPolicyId = useId();
  const isPublic = projectRoles?.guest === 'READ';
  const publicDisabled = !allowPublicRepositories && !isPublic;
  const selectedPublic = watch('guest') === 'READ';
  let visibilityChange: VisibilityChange = null;
  if (selectedPublic !== isPublic) {
    visibilityChange = selectedPublic ? 'toPublic' : 'toPrivate';
  }
  return (
    <Box>
      <form>
        <VStack spacing={10} mt={6}>
          <FormControl as="fieldset">
            <Box borderWidth="1px" borderRadius="lg" overflow="hidden" p={4}>
              <FormLabel as="legend">
                Visibility{' '}
                <Badge
                  fontSize="x-small"
                  colorScheme={isPublic ? 'teal' : 'gray'}
                  variant="outline"
                  borderRadius="full"
                  px={2}
                >
                  {isPublic ? 'Public' : 'Private'}
                </Badge>
              </FormLabel>
              <Controller
                control={control}
                name="guest"
                render={({ field: { onChange, value } }) => (
                  <RadioGroup colorScheme="teal" value={getRole(value)} onChange={onChange}>
                    <Stack spacing={4}>
                      <Radio value="NONE" alignItems="flex-start">
                        <Text as="span" display="block" fontWeight="semibold">
                          Private
                        </Text>
                        <Text as="span" display="block" fontSize="sm" color={descriptionColor} maxW="50ch">
                          Only users and apps with a repository role have access.
                        </Text>
                      </Radio>
                      <Box>
                        <Radio
                          id={publicRadioId}
                          value="READ"
                          isDisabled={publicDisabled}
                          aria-describedby={publicDisabled ? publicPolicyId : undefined}
                        >
                          <Text as="span" fontWeight="semibold">
                            Public
                          </Text>
                        </Radio>
                        <Box ms={6} maxW="50ch" fontSize="sm" color={descriptionColor}>
                          <Box
                            as="label"
                            htmlFor={publicRadioId}
                            display="block"
                            cursor={publicDisabled ? undefined : 'pointer'}
                          >
                            <Text as="span" display="block">
                              Anyone who signs in can read this repository.
                            </Text>
                            <Text as="span" display="block">
                              Apps with guest access can read it too.
                            </Text>
                          </Box>
                          {publicDisabled && (
                            <Box id={publicPolicyId} mt={2}>
                              <Text>This project doesn&apos;t allow public repositories.</Text>
                              <Text>
                                A project owner can allow them in{' '}
                                <Link
                                  as={NextLink}
                                  href={`/app/projects/${projectName}/settings/roles`}
                                  textDecoration="underline"
                                  whiteSpace="nowrap"
                                >
                                  Project Settings
                                </Link>
                                .
                              </Text>
                            </Box>
                          )}
                        </Box>
                      </Box>
                    </Stack>
                  </RadioGroup>
                )}
              />
            </Box>
          </FormControl>
          <FormControl as="fieldset">
            <Box borderWidth="1px" borderRadius="lg" overflow="hidden" p={4}>
              <FormLabel as="legend">Member</FormLabel>
              <Controller
                control={control}
                name="member"
                render={({ field: { onChange, value } }) => (
                  <RadioGroup colorScheme="teal" value={getRole(value)} onChange={onChange}>
                    <Flex wrap="wrap" gap={{ base: 4, lg: 20 }}>
                      <Radio value="ADMIN">Admin</Radio>
                      <Radio value="WRITE">Write</Radio>
                      <Radio value="READ">Read</Radio>
                      <Radio value="NONE">No member role</Radio>
                    </Flex>
                  </RadioGroup>
                )}
              />
            </Box>
          </FormControl>
        </VStack>
        <Flex gap={4} mt={10}>
          <Spacer />
          <ConfirmUpdateRepositoryProjectRoles
            projectName={projectName}
            repoName={repoName}
            handleSubmit={handleSubmit}
            isDirty={isDirty}
            reset={reset}
            visibilityChange={visibilityChange}
          />
        </Flex>
      </form>
    </Box>
  );
};
