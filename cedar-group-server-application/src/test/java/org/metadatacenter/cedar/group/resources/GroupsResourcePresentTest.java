package org.metadatacenter.cedar.group.resources;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The server reads values that earlier code guarantees, such as an injected service or an asserted
 * parameter, through one guard, so a broken guarantee fails with a message saying what was missing.
 */
class GroupsResourcePresentTest {

  @Test
  void aPresentValueIsReturned() {
    Object value = new Object();
    Assertions.assertSame(value, GroupsResource.present(value, "unused"));
  }

  @Test
  void aMissingValueFailsWithTheGivenMessage() {
    IllegalStateException e = Assertions.assertThrows(IllegalStateException.class,
        () -> GroupsResource.present(null, "The group server's searchPermissionEnqueueService was not injected"));
    Assertions.assertEquals("The group server's searchPermissionEnqueueService was not injected", e.getMessage());
  }
}
